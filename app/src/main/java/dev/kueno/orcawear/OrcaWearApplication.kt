package dev.kueno.orcawear

import android.app.Application

class OrcaWearApplication : Application() {

    val chatRepository: ChatRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ChatRepository(this)
    }
}
