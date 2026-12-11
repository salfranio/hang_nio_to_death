package com.shuto.happyvalley.niolocalbackend

import android.app.Application
import com.shuto.happyvalley.niolocalbackend.crypto.NioCrypto
import com.shuto.happyvalley.niolocalbackend.service.LocalBackendService
import com.shuto.happyvalley.niolocalbackend.storage.EncryptedConfigStore

class LocalBackendApp : Application() {

    val configStore: EncryptedConfigStore by lazy { EncryptedConfigStore(this) }

    override fun onCreate() {
        super.onCreate()
        NioCrypto.ensureBouncyCastleProvider()
        LocalBackendService.ensureNotificationChannel(this)
    }
}
