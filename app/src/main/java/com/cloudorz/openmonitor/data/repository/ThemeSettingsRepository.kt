package com.cloudorz.openmonitor.data.repository

interface ThemeSettingsRepository {
    var colorMode: Int
    var keyColor: Int
    var colorStyle: String
    var colorSpec: String
    var pageScale: Float
    var updateChannel: Int
    var dualCellEnabled: Boolean
    var cpuCalcMode: Int
    var downloadMirror: Int
    var hideFromRecents: Boolean
}
