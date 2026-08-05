package io.github.immichmediapicker

import android.app.Application
import io.github.immichmediapicker.data.ImmichRepository
import kotlin.concurrent.thread

class ImmichPickerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val repository = ImmichRepository.get(this)
        thread(name = "immich-local-media-index", isDaemon = true) {
            repository.warmLocalMediaIndex()
        }
    }
}
