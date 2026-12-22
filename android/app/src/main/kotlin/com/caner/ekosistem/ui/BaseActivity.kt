package com.caner.ekosistem.ui

import android.content.Context
import androidx.activity.ComponentActivity
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.Container
import com.caner.ekosistem.EkosistemApp

/**
 * Bütün ekranların ortak yanı: seçili dil ve alıcı ile keşfin yaşam döngüsü. Alıcı ve cihaz listesi
 * uygulama genelinde tektir; hangi ekran açık olursa olsun çalışır ([Container.screenShown]).
 */
abstract class BaseActivity : ComponentActivity() {
    protected val container: Container get() = (application as EkosistemApp).container

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onStart() {
        super.onStart()
        container.screenShown()
    }

    override fun onStop() {
        super.onStop()
        container.screenHidden()
    }
}
