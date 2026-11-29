package com.cloudorz.openmonitor.core.common

/**
 * Legacy import location. The canonical type lives in `core-model` so that
 * schema types like [com.cloudorz.openmonitor.core.model.signal.CellularSnapshot]
 * can reference it without the module-graph inversion.
 *
 * Existing call sites that import [com.cloudorz.openmonitor.core.common.PrivilegeMode]
 * continue to work via this typealias.
 */
typealias PrivilegeMode = com.cloudorz.openmonitor.core.model.PrivilegeMode
