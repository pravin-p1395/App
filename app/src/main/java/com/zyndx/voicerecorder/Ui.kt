package com.zyndx.voicerecorder

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Environment
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

val BG = Color.parseColor("#111A2B")

fun Context.recordingsDir(): File = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir
fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.label(value: String, size: Float) = TextView(this).apply {
    text = value
    textSize = size
    setTextColor(Color.WHITE)
    setPadding(0, dp(6), 0, dp(6))
}

fun Context.button(value: String, action: () -> Unit) = Button(this).apply {
    text = value
    isAllCaps = false
    setOnClickListener { action() }
}

fun Activity.screen(): LinearLayout {
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(20))
    }
    setContentView(FrameLayout(this).apply {
        fitsSystemWindows = true
        setBackgroundColor(BG)
        addView(body)
    })
    return body
}
