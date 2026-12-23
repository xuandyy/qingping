package com.qingping.app

import android.app.Application
import android.content.Context
import com.qingping.app.data.QingPingRepository

class QingPingApp : Application() {

    lateinit var repository: QingPingRepository
        private set

    override fun onCreate() {
        super.onCreate()
        repository = QingPingRepository(this)
    }

    companion object {
        fun from(context: Context): QingPingApp {
            return context.applicationContext as QingPingApp
        }
    }
}
