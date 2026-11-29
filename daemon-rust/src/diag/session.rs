//! DIAG orchestration — owns the per-process QRTR sockets to NAS / DMS
//! and serialises queries against them.
//!
//! Design: one `DiagSession` per daemon process, kept inside an
//! `Arc<Mutex<Option<_>>>` so the IPC layer can lazily initialise it on
//! the first `diag_status` / `diag_query` and reuse the connections
//! across IPC client connections. NAS and DMS each own a connected
//! `QrtrSocket`; the lookup socket is also kept around so we can
//! refresh the service list on demand.
//!
//! Phase B implements one-shot queries only. Phase 2B will extend this
//! with an indication-subscribe machinery (`NAS_INDICATION_REGISTER`
//! plus a reader thread) running on its own `QrtrSocket`.

use std::io;
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

use crate::diag::dms::{
    self, BandCapabilities, DeviceRevId, Ids, OperatingModeResp, SoftwareVersion,
    StringResponse,
};
use crate::diag::nas::{
    self, CellLocationInfo, HomeNetwork, LteCphyCaInfo, OperatorName, RfBandInfo,
    SignalInfo, SysInfo, TxRxInfo,
};
use crate::diag::qmi_client::{
    self, service, QmiHeader, QrtrSocket, ServerEntry, SockAddrQrtr, QMI_FLAG_INDICATION,
};
use crate::diag::tlv::{self, TlvError};

/// Default timeout for any synchronous QMI request.
const DEFAULT_TIMEOUT: Duration = Duration::from_millis(2000);

/// Lookup probe timeout — short, the kernel name service answers in
/// milliseconds when the modem is alive.
const LOOKUP_TIMEOUT: Duration = Duration::from_millis(500);

/// Per-subscriber indication queue bound; a stalled IPC client drops
/// indications instead of growing daemon memory without limit.
const INDICATION_QUEUE_CAPACITY: usize = 1024;

/// DIAG session error kinds.
#[derive(Debug)]
pub enum DiagError {
    Io(io::Error),
    /// The named service (NAS/DMS/...) was not announced by the kernel
    /// name service. Either the modem is offline or the SoC isn't
    /// Qualcomm.
    ServiceUnavailable(&'static str),
    /// Modem returned a non-zero RESULT_TLV. `error_code` is QMI vendor
    /// specific (see libqmi `qmi-error-types.h`).
    Modem {
        service: &'static str,
        message: u16,
        error_code: u16,
    },
    /// TLV parsing failed.
    Decode(TlvError),
}

impl std::fmt::Display for DiagError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Io(e) => write!(f, "io: {e}"),
            Self::ServiceUnavailable(s) => write!(f, "service '{s}' not announced"),
            Self::Modem { service, message, error_code } => write!(
                f,
                "modem error: {service} msg=0x{message:04x} err=0x{error_code:04x}"
            ),
            Self::Decode(e) => write!(f, "decode: {e}"),
        }
    }
}

impl std::error::Error for DiagError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Io(e) => Some(e),
            Self::Decode(e) => Some(e),
            _ => None,
        }
    }
}

impl From<io::Error> for DiagError {
    fn from(e: io::Error) -> Self {
        Self::Io(e)
    }
}

impl From<TlvError> for DiagError {
    fn from(e: TlvError) -> Self {
        Self::Decode(e)
    }
}

/// Per-process DIAG state.
pub struct DiagSession {
    lookup_sock: QrtrSocket,
    nas_sock: Option<QrtrSocket>,
    dms_sock: Option<QrtrSocket>,
    /// Snapshot of the kernel name service the last time we looked.
    servers: Vec<ServerEntry>,
    /// QMI transaction id counter — wraps around at u16::MAX, that's
    /// fine because no two outstanding txns ever share a value at the
    /// per-service serialisation we enforce.
    txid: AtomicU16,
    /// Reader thread that consumes NAS indications. Spawned lazily on
    /// first `subscribe_indications` call. Held but never joined —
    /// the kernel cleans up when the daemon process exits.
    indication_reader: Option<JoinHandle<()>>,
    /// Live mpsc senders for every IPC client subscribed to
    /// indications. Reader thread broadcasts each parsed
    /// [`DiagIndication`] to all of them; senders that fail to send
    /// (because the receiver was dropped) are pruned via `retain`.
    indication_subs: Arc<Mutex<Vec<mpsc::SyncSender<DiagIndication>>>>,
}

/// One indication fan-out event. The `payload` is the same JSON shape
/// the App already consumes for the equivalent one-shot `diag_query`,
/// so the App can reuse its decoders.
#[derive(Debug, Clone)]
pub struct DiagIndication {
    /// Short tag — `"sig_info"` / `"sys_info"` / `"serving_system"` /
    /// `"rf_band"`. Stable across daemon versions; new sources are
    /// added at the end.
    pub source: &'static str,
    /// Wall-clock microseconds since UNIX epoch.
    pub ts_us: u64,
    /// Decoded payload — schema matches the same-named `diag_query`
    /// response.
    pub payload: serde_json::Value,
}

impl DiagSession {
    /// Open the lookup socket and probe for NAS / DMS service ports.
    /// Connects sockets eagerly so subsequent queries are pure I/O.
    pub fn open() -> io::Result<Self> {
        let lookup_sock = QrtrSocket::open()?;
        let servers = lookup_sock.lookup_services(0, 0, LOOKUP_TIMEOUT)?;

        let nas_sock = match servers.iter().find(|s| s.service == service::NAS) {
            Some(s) => Some(connect_to_service(*s)?),
            None => None,
        };
        let dms_sock = match servers.iter().find(|s| s.service == service::DMS) {
            Some(s) => Some(connect_to_service(*s)?),
            None => None,
        };

        Ok(Self {
            lookup_sock,
            nas_sock,
            dms_sock,
            servers,
            txid: AtomicU16::new(1),
            indication_reader: None,
            indication_subs: Arc::new(Mutex::new(Vec::new())),
        })
    }

    /// Subscribe a new IPC client to NAS indications. Lazily spawns
    /// the reader thread and sends `NAS_INDICATION_REGISTER` to the
    /// modem on first call. Subsequent calls just push another
    /// sender into the broadcast list.
    pub fn subscribe_indications(
        &mut self,
    ) -> Result<mpsc::Receiver<DiagIndication>, DiagError> {
        if self.indication_reader.is_none() {
            self.start_indication_reader()?;
        }
        let (tx, rx) = mpsc::sync_channel(INDICATION_QUEUE_CAPACITY);
        self.indication_subs.lock().unwrap().push(tx);
        Ok(rx)
    }

    fn start_indication_reader(&mut self) -> Result<(), DiagError> {
        let nas = self
            .servers
            .iter()
            .find(|s| s.service == service::NAS)
            .copied()
            .ok_or(DiagError::ServiceUnavailable("nas"))?;
        let sock = QrtrSocket::open()?;
        sock.connect_to(SockAddrQrtr::new(nas.node, nas.port))?;

        // Build NAS_INDICATION_REGISTER request body. TLV ids per
        // libqmi-glib `nas-indication-register-input.c` (NOT the
        // mapping in qmi-fields-v3.md §2.2 which mis-aliased them):
        //
        //   0x12  Serving System Events Reporting Indicator
        //   0x14  Signal Info Reporting Indicator        (→ msg 0x0051 SIG_INFO_IND)
        //   0x1A  System Info Reporting Indicator        (→ msg 0x004E SYS_INFO_IND)
        //   0x1B  Network Time Reporting Indicator       (→ msg 0x002C NETWORK_TIME_IND)
        //   0x20  RF Band Info Reporting Indicator       (→ msg 0x0066 RF_BAND_INFO_IND)
        //
        // Each indicator is a 1-byte boolean (0=off, 1=on).
        let mut body = Vec::new();
        tlv::append(&mut body, 0x12, &[1u8]);
        tlv::append(&mut body, 0x14, &[1u8]);
        tlv::append(&mut body, 0x1A, &[1u8]);
        tlv::append(&mut body, 0x1B, &[1u8]);
        tlv::append(&mut body, 0x20, &[1u8]);

        // Short timeout for the register response. Reader thread runs
        // afterwards with a longer timeout so it doesn't busy-spin.
        sock.set_recv_timeout(Duration::from_millis(2_000))?;
        let txid = self.next_txid();
        let req = qmi_client::encode_request(txid, nas::MSG_INDICATION_REGISTER, &body);
        sock.send(&req)?;
        // Read the response and log the result_code so we know the
        // modem accepted the registration. Old behaviour (silently
        // ignore) made indication subscription failures invisible.
        let mut buf = [0u8; 4096];
        match sock.recv_from(&mut buf) {
            Ok((n, _)) => match QmiHeader::parse(&buf[..n]) {
                Ok((hdr, resp_body)) => {
                    let r = crate::diag::tlv::read_result(resp_body);
                    log::info!(
                        "diag: NAS_INDICATION_REGISTER msg_id=0x{:04x} flag=0x{:02x} result={:?}",
                        hdr.msg_id, hdr.flag, r
                    );
                }
                Err(e) => log::warn!("diag: register response parse: {e}"),
            },
            Err(e) => log::warn!("diag: register response recv: {e}"),
        }

        // INDICATION_REGISTER alone enables the *channel* but the modem
        // only pushes SIG_INFO_IND when something crosses a threshold
        // or a configured delta. Send NAS_SET_EVENT_REPORT to enable
        // delta-driven reporting (no time-based forced refresh exists
        // in the standard QMI spec; the App's heartbeat poll covers
        // that case for stable signal).
        //
        // Each delta TLV is **2 bytes** per libqmi-glib
        // `nas-set-event-report-input.c`:
        //   u8 report (0=disable, 1=enable)
        //   u8 delta  (1 dB or 0.1 dB units depending on field)
        //
        // Earlier I sent 10-byte payloads with min/max periods and got
        // QMI_ERR_MALFORMED_MSG (error_code=1) — that format is from a
        // different message family.
        //
        // TLV ids:
        //   0x10 Signal Strength Indicator (legacy thresholds — always send)
        //   0x13 RSSI Indicator             (delta dB)
        //   0x16 SINR Indicator             (delta level)
        //   0x19 LTE SINR Delta             (0.1 dB units; e.g. 5 = 0.5 dB)
        //   0x1A LTE RSRP Delta             (1 dB units)
        //   0x1B LTE RSRQ Delta             (1 dB units)
        //   0x1F NR5G RSRP Delta            (1 dB units)
        //   0x20 NR5G SNR Delta             (0.1 dB units)
        //   0x21 NR5G RSRQ Delta            (0.5 dB units)
        let mut event_body = Vec::new();

        // TLV 0x11 — RF Band Information Indicator (single u8 boolean).
        // Simplest of all set_event_report TLVs; if even this is
        // MALFORMED, we know our framing is broken (not the field ids).
        tlv::append(&mut event_body, 0x11, &[1u8]);

        sock.set_recv_timeout(Duration::from_millis(2_000))?;
        let txid = self.next_txid();
        let req = qmi_client::encode_request(txid, nas::MSG_SET_EVENT_REPORT, &event_body);
        sock.send(&req)?;
        match sock.recv_from(&mut buf) {
            Ok((n, _)) => match QmiHeader::parse(&buf[..n]) {
                Ok((hdr, resp_body)) => {
                    let r = crate::diag::tlv::read_result(resp_body);
                    log::info!(
                        "diag: NAS_SET_EVENT_REPORT msg_id=0x{:04x} result={:?}",
                        hdr.msg_id, r
                    );
                }
                Err(e) => log::warn!("diag: set_event_report response parse: {e}"),
            },
            Err(e) => log::warn!("diag: set_event_report response recv: {e}"),
        }

        // Long timeout for the steady-state reader.
        sock.set_recv_timeout(Duration::from_secs(60))?;

        let subs = self.indication_subs.clone();
        let handle = std::thread::Builder::new()
            .name("om-diag-ind".to_string())
            .spawn(move || indication_reader_loop(sock, subs))
            .map_err(io::Error::other)
            .map_err(DiagError::Io)?;
        self.indication_reader = Some(handle);
        Ok(())
    }

    /// Refresh the kernel name service snapshot. Useful after a modem
    /// reset (server ports can move).
    pub fn refresh_lookup(&mut self) -> io::Result<()> {
        self.servers = self.lookup_sock.lookup_services(0, 0, LOOKUP_TIMEOUT)?;
        Ok(())
    }

    /// Full re-init: refresh the kernel name-service snapshot, drop
    /// the existing per-service sockets, and rebind to whatever ports
    /// NAS / DMS now occupy. The indication reader thread is **not**
    /// restarted automatically — subscribers need to call
    /// [`subscribe_indications`] again to register a fresh receiver
    /// once `refresh` succeeds.
    ///
    /// Use after a modem reset (kernel pushes `BYE` then a fresh set
    /// of `NEW_SERVER` packets; the daemon's existing connect()-ed
    /// fds are now stale).
    pub fn refresh(&mut self) -> io::Result<()> {
        self.refresh_lookup()?;
        self.nas_sock = match self.servers.iter().find(|s| s.service == service::NAS) {
            Some(s) => Some(connect_to_service(*s)?),
            None => None,
        };
        self.dms_sock = match self.servers.iter().find(|s| s.service == service::DMS) {
            Some(s) => Some(connect_to_service(*s)?),
            None => None,
        };
        // Drop indication thread join handle — the kernel-side socket
        // is closed when the previous QrtrSocket was dropped; the
        // thread will exit on its own (error from recv_from). Next
        // subscribe_indications() call will spawn a fresh one.
        self.indication_reader = None;
        // Drop existing subscriber senders too — the receivers will
        // see Disconnected and the App can re-subscribe.
        self.indication_subs.lock().unwrap().clear();
        Ok(())
    }

    /// Are NAS / DMS each present in the most recent lookup?
    pub fn status(&self) -> SessionStatus {
        SessionStatus {
            nas_available: self.nas_sock.is_some(),
            dms_available: self.dms_sock.is_some(),
            announced_servers: self.servers.len(),
            announced_service_ids: self.servers.iter().map(|s| s.service).collect(),
        }
    }

    fn next_txid(&self) -> u16 {
        let t = self.txid.fetch_add(1, Ordering::Relaxed);
        if t == 0 {
            // 0 reserved as "invalid" sentinel by some libqmi callers.
            self.txid.fetch_add(1, Ordering::Relaxed)
        } else {
            t
        }
    }

    fn nas(&self) -> Result<&QrtrSocket, DiagError> {
        self.nas_sock.as_ref().ok_or(DiagError::ServiceUnavailable("nas"))
    }

    fn dms(&self) -> Result<&QrtrSocket, DiagError> {
        self.dms_sock.as_ref().ok_or(DiagError::ServiceUnavailable("dms"))
    }

    fn nas_request(&self, msg_id: u16, body: &[u8]) -> Result<Vec<u8>, DiagError> {
        let sock = self.nas()?;
        let txid = self.next_txid();
        let (_hdr, payload) = sock.request(txid, msg_id, body, DEFAULT_TIMEOUT)?;
        Ok(payload)
    }

    fn dms_request(&self, msg_id: u16, body: &[u8]) -> Result<Vec<u8>, DiagError> {
        let sock = self.dms()?;
        let txid = self.next_txid();
        let (_hdr, payload) = sock.request(txid, msg_id, body, DEFAULT_TIMEOUT)?;
        Ok(payload)
    }

    fn check_modem_result(
        result: Option<crate::diag::tlv::QmiResult>,
        service: &'static str,
        message: u16,
    ) -> Result<(), DiagError> {
        match result {
            Some(r) if r.is_ok() => Ok(()),
            Some(r) => Err(DiagError::Modem { service, message, error_code: r.error_code }),
            None => Ok(()), // RESULT_TLV missing — some indication-style payloads omit it; pass through.
        }
    }

    // ── NAS queries ──────────────────────────────────────────────────

    pub fn query_signal_info(&self) -> Result<SignalInfo, DiagError> {
        let body = self.nas_request(nas::MSG_GET_SIGNAL_INFO, &[])?;
        let s = SignalInfo::parse(&body)?;
        Self::check_modem_result(s.result, "nas", nas::MSG_GET_SIGNAL_INFO)?;
        Ok(s)
    }

    pub fn query_legacy_signal_strength(
        &self,
    ) -> Result<nas::LegacySignalStrength, DiagError> {
        let body = self.nas_request(nas::MSG_GET_SIGNAL_STRENGTH, &[])?;
        let r = crate::diag::tlv::read_result(&body);
        Self::check_modem_result(r, "nas", nas::MSG_GET_SIGNAL_STRENGTH)?;
        nas::LegacySignalStrength::parse(&body)?
            .ok_or(DiagError::Decode(TlvError::Truncated))
    }

    pub fn query_sys_info(&self) -> Result<SysInfo, DiagError> {
        let body = self.nas_request(nas::MSG_GET_SYS_INFO, &[])?;
        let s = SysInfo::parse(&body)?;
        Self::check_modem_result(s.result, "nas", nas::MSG_GET_SYS_INFO)?;
        Ok(s)
    }

    pub fn query_cell_location(&self) -> Result<CellLocationInfo, DiagError> {
        let body = self.nas_request(nas::MSG_GET_CELL_LOCATION_INFO, &[])?;
        let c = CellLocationInfo::parse(&body)?;
        Self::check_modem_result(c.result, "nas", nas::MSG_GET_CELL_LOCATION_INFO)?;
        Ok(c)
    }

    pub fn query_lte_cphy_ca(&self) -> Result<LteCphyCaInfo, DiagError> {
        let body = self.nas_request(nas::MSG_GET_LTE_CPHY_CA_INFO, &[])?;
        let c = LteCphyCaInfo::parse(&body)?;
        Self::check_modem_result(c.result, "nas", nas::MSG_GET_LTE_CPHY_CA_INFO)?;
        Ok(c)
    }

    pub fn query_rf_band_info(&self) -> Result<RfBandInfo, DiagError> {
        let body = self.nas_request(nas::MSG_GET_RF_BAND_INFO, &[])?;
        let r = RfBandInfo::parse(&body)?;
        Self::check_modem_result(r.result, "nas", nas::MSG_GET_RF_BAND_INFO)?;
        Ok(r)
    }

    pub fn query_home_network(&self) -> Result<HomeNetwork, DiagError> {
        let body = self.nas_request(nas::MSG_GET_HOME_NETWORK, &[])?;
        let h = HomeNetwork::parse(&body)?;
        Self::check_modem_result(h.result, "nas", nas::MSG_GET_HOME_NETWORK)?;
        Ok(h)
    }

    pub fn query_operator_name(&self) -> Result<OperatorName, DiagError> {
        let body = self.nas_request(nas::MSG_GET_OPERATOR_NAME, &[])?;
        let o = OperatorName::parse(&body)?;
        Self::check_modem_result(o.result, "nas", nas::MSG_GET_OPERATOR_NAME)?;
        Ok(o)
    }

    /// Query NAS_GET_TX_RX_INFO for the requested radio interface.
    /// `radio_if` constants per libqmi: 4=GSM 5=UMTS 8=LTE 9=NR5G.
    pub fn query_tx_rx_info(&self, radio_if: u8) -> Result<TxRxInfo, DiagError> {
        let mut req = Vec::new();
        crate::diag::tlv::append(&mut req, 0x01, &[radio_if]);
        let body = self.nas_request(nas::MSG_GET_TX_RX_INFO, &req)?;
        let r = TxRxInfo::parse(&body)?;
        Self::check_modem_result(r.result, "nas", nas::MSG_GET_TX_RX_INFO)?;
        Ok(r)
    }

    pub fn query_hardware_rev(&self) -> Result<dms::StringResponse, DiagError> {
        let body = self.dms_request(dms::MSG_GET_DEVICE_HARDWARE_REV, &[])?;
        let s = dms::StringResponse::parse(&body)?;
        Self::check_modem_result(s.result, "dms", dms::MSG_GET_DEVICE_HARDWARE_REV)?;
        Ok(s)
    }

    // ── DMS queries ──────────────────────────────────────────────────

    pub fn query_ids(&self) -> Result<Ids, DiagError> {
        let body = self.dms_request(dms::MSG_GET_IDS, &[])?;
        let i = Ids::parse(&body)?;
        Self::check_modem_result(i.result, "dms", dms::MSG_GET_IDS)?;
        Ok(i)
    }

    pub fn query_device_rev_id(&self) -> Result<DeviceRevId, DiagError> {
        let body = self.dms_request(dms::MSG_GET_DEVICE_REV_ID, &[])?;
        let d = DeviceRevId::parse(&body)?;
        Self::check_modem_result(d.result, "dms", dms::MSG_GET_DEVICE_REV_ID)?;
        Ok(d)
    }

    pub fn query_software_version(&self) -> Result<SoftwareVersion, DiagError> {
        let body = self.dms_request(dms::MSG_GET_SOFTWARE_VERSION, &[])?;
        let s = SoftwareVersion::parse(&body)?;
        Self::check_modem_result(s.result, "dms", dms::MSG_GET_SOFTWARE_VERSION)?;
        Ok(s)
    }

    pub fn query_operating_mode(&self) -> Result<OperatingModeResp, DiagError> {
        let body = self.dms_request(dms::MSG_GET_OPERATING_MODE, &[])?;
        let m = OperatingModeResp::parse(&body)?;
        Self::check_modem_result(m.result, "dms", dms::MSG_GET_OPERATING_MODE)?;
        Ok(m)
    }

    pub fn query_band_capabilities(&self) -> Result<BandCapabilities, DiagError> {
        let body = self.dms_request(dms::MSG_GET_BAND_CAPABILITIES, &[])?;
        let c = BandCapabilities::parse(&body)?;
        Self::check_modem_result(c.result, "dms", dms::MSG_GET_BAND_CAPABILITIES)?;
        Ok(c)
    }

    pub fn query_manufacturer(&self) -> Result<StringResponse, DiagError> {
        let body = self.dms_request(dms::MSG_GET_DEVICE_MFR, &[])?;
        let s = StringResponse::parse(&body)?;
        Self::check_modem_result(s.result, "dms", dms::MSG_GET_DEVICE_MFR)?;
        Ok(s)
    }

    pub fn query_model(&self) -> Result<StringResponse, DiagError> {
        let body = self.dms_request(dms::MSG_GET_DEVICE_MODEL_ID, &[])?;
        let s = StringResponse::parse(&body)?;
        Self::check_modem_result(s.result, "dms", dms::MSG_GET_DEVICE_MODEL_ID)?;
        Ok(s)
    }
}

fn indication_reader_loop(
    sock: QrtrSocket,
    subs: Arc<Mutex<Vec<mpsc::SyncSender<DiagIndication>>>>,
) {
    log::info!("diag: indication reader thread started");
    let mut buf = [0u8; 4096];
    let mut total_frames = 0u64;
    let mut total_pushed = 0u64;
    loop {
        match sock.recv_from(&mut buf) {
            Ok((n, _)) => {
                total_frames += 1;
                if let Some(ind) = parse_qmi_indication(&buf[..n]) {
                    log::debug!(
                        "diag: indication source={} payload_len={}",
                        ind.source,
                        n
                    );
                    let mut subs = subs.lock().unwrap();
                    let before = subs.len();
                    subs.retain(|s| {
                        !matches!(s.try_send(ind.clone()), Err(mpsc::TrySendError::Disconnected(_)))
                    });
                    total_pushed += subs.len() as u64;
                    if subs.len() != before {
                        log::info!("diag: pruned {} dead subs", before - subs.len());
                    }
                } else if n >= 5 {
                    // Frame parsed-but-not-an-indication or unknown msg_id —
                    // surface at INFO so we can see exactly what the modem
                    // is pushing while we work out which msg_ids the
                    // current firmware emits.
                    log::info!(
                        "diag: ignored frame n={} flag=0x{:02x} msg_id=0x{:02x}{:02x}",
                        n, buf[0], buf[4], buf[3]
                    );
                }
                if total_frames % 16 == 0 {
                    log::info!(
                        "diag: reader frames={} pushed={}",
                        total_frames, total_pushed
                    );
                }
            }
            Err(e)
                if e.kind() == io::ErrorKind::Interrupted
                    || e.kind() == io::ErrorKind::WouldBlock =>
            {
                continue;
            }
            Err(e) => {
                log::warn!("diag: indication reader exiting: {e}");
                break;
            }
        }
    }
}

fn parse_qmi_indication(buf: &[u8]) -> Option<DiagIndication> {
    let (hdr, body) = QmiHeader::parse(buf).ok()?;
    if hdr.flag != QMI_FLAG_INDICATION {
        return None;
    }
    let now_us = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0);
    let (source, payload) = match hdr.msg_id {
        nas::MSG_IND_SIG_INFO => {
            let info = SignalInfo::parse(body).ok()?;
            ("sig_info", crate::diag::json::signal_info_to_json(&info))
        }
        nas::MSG_IND_SYS_INFO => {
            let info = SysInfo::parse(body).ok()?;
            ("sys_info", crate::diag::json::sys_info_to_json(&info))
        }
        nas::MSG_IND_SERVING_SYSTEM => (
            "serving_system",
            serde_json::json!({"raw_len": body.len()}),
        ),
        nas::MSG_IND_RF_BAND_INFO => {
            let info = RfBandInfo::parse(body).ok()?;
            ("rf_band", crate::diag::json::rf_band_info_to_json(&info))
        }
        _ => return None,
    };
    Some(DiagIndication {
        source,
        ts_us: now_us,
        payload,
    })
}

fn connect_to_service(srv: ServerEntry) -> io::Result<QrtrSocket> {
    let sock = QrtrSocket::open()?;
    sock.connect_to(SockAddrQrtr::new(srv.node, srv.port))?;
    Ok(sock)
}

/// Snapshot of which services are reachable. Surfaced to the App via
/// `diag_status`.
#[derive(Debug, Clone)]
pub struct SessionStatus {
    pub nas_available: bool,
    pub dms_available: bool,
    pub announced_servers: usize,
    /// All `service` ids the kernel announced. Useful for diagnosing
    /// "modem online but a specific service didn't register" cases.
    pub announced_service_ids: Vec<u32>,
}
