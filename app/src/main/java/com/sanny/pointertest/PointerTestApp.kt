package com.sanny.pointertest

import android.app.Application
import android.os.Build
import org.lsposed.hiddenapibypass.HiddenApiBypass

class PointerTestApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LogConsoleStore.init()
        ControllerConfigStore.ensureLoaded(this)
        Logger.log(
            "App",
            "Versi: v${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}) | " +
                "metodeDipilih=${ControllerConfigStore.uhidConnectionPreference.value.name} | " +
                "metodeAktif=${ControllerStateController.activeUhidMethod.value.name}"
        )
        PointerModeController.ensureLoaded(this)
        NormalModeSettings.ensureLoaded(this)
        AppMouseSettings.ensureLoaded(this)
        AppGroupStore.ensureLoaded(this)
        GeneralAppSettings.ensureLoaded(this)
        GeneralAppSettings.applyTheme()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
                Logger.log("App", "HiddenApiBypass berhasil diaktifkan")
            } catch (t: Throwable) {
                Logger.log("App", "Gagal inisialisasi HiddenApiBypass: ${t.message}")
            }
        }
        BackendSelector.init(this)
        ControllerService.syncAutoController(this)
    }
}
