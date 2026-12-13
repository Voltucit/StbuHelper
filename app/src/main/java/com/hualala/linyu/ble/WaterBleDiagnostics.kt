package com.hualala.linyu.ble

import android.util.Log
import cn.stbu.helper.BuildConfig

/** Debug-only operation names and outcomes for the ADB report. No addresses or frame contents. */
internal object WaterBleDiagnostics {
    fun event(operation: String, outcome: String) {
        if (BuildConfig.DEBUG) Log.i("StbuWaterDiag", "op=$operation event=$outcome")
    }

    fun command(code: Int, outcome: String) = event("cmd_$code", outcome)
}
