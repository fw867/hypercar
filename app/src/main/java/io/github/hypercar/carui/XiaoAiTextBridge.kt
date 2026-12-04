package io.github.hypercar.carui

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.Display
import io.github.hypercar.R

/** Observed on installed XiaoAi 8.2.70; explicit user action only, not a stable SDK contract. */
internal object XiaoAiTextBridge {
    fun send(context: Context, text: String) {
        if (text.isBlank() || text.length > 300) throw CarUiTextError(CarUiText(R.string.car_speech_invalid_text), context)
        val component = ComponentName("com.miui.voiceassist", "com.xiaomi.voiceassistant.ShareReceiverActivity")
        val info = context.packageManager.getActivityInfo(component, 0)
        if (!info.enabled || !info.exported || !info.applicationInfo.enabled) {
            throw CarUiTextError(CarUiText(R.string.car_speech_xiaoai_unavailable), context)
        }
        if (info.permission != null && context.checkSelfPermission(info.permission) != PackageManager.PERMISSION_GRANTED) {
            throw CarUiTextError(CarUiText(R.string.car_speech_xiaoai_permission), context)
        }
        val intent = Intent("com.miui.voiceassist.action.PUSH_QUERY")
            .setComponent(component).setType("text/plain").putExtra("assist_query", text)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Keep our own D1 subtitle visible; open the phone assistant on the phone display.
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
        context.applicationContext.startActivity(intent, options)
    }
}
