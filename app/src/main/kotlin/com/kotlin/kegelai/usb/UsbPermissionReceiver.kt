package com.kotlin.kegelai.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager

class UsbPermissionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if ("com.kotlin.kegelai.USB_PERMISSION" == intent.action) {
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            // 这里可以调用你的 SDK 或打印日志
        }
    }
}
