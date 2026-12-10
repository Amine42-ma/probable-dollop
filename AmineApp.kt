package com.amine.app

import android.app.Application
import com.amine.app.di.AppContainer
import com.amine.app.mind.MindHub

class AmineApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // «عقل أمين»: تعلم دوري من الإنترنت وإنجاز الكتابة المؤجلة (يحتاج اتصالاً، ولا يفعل شيئاً دونه).
        runCatching { MindHub.schedule(this) }
    }
}
