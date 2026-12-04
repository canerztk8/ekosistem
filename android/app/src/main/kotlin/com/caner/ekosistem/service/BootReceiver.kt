package com.caner.ekosistem.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.caner.ekosistem.EkosistemApp

/** Telefon açılınca ya da uygulama güncellenince "Arka planda al" açıksa dinlemeyi yeniden başlatır. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if ((context.applicationContext as EkosistemApp).container.backgroundReceiving()) ListenService.start(context)
    }
}
