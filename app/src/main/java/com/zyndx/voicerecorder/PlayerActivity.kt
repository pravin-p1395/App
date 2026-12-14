package com.zyndx.voicerecorder

import android.app.Activity
import android.os.*
import android.view.Gravity
import android.view.MotionEvent
import android.widget.*
import android.net.Uri

class PlayerActivity : Activity() {
    private lateinit var view: VideoView
    private lateinit var bar: SeekBar
    private lateinit var time: TextView
    private var position = 0
    private var wasPlaying = true
    private var downX = 0f
    private var downPosition = 0
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            bar.max = view.duration.coerceAtLeast(0)
            bar.progress = view.currentPosition
            time.text = "${format(view.currentPosition)} / ${format(view.duration)}"
            handler.postDelayed(this, 300)
        }
    }

    private fun format(ms: Int): String {
        val s = ms.coerceAtLeast(0) / 1000
        return "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    }

    private fun seek(target: Int) = view.seekTo(target.coerceIn(0, view.duration.coerceAtLeast(0)))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = Uri.parse(intent.getStringExtra("uri") ?: return finish())
        val root = screen()
        root.addView(label(intent.getStringExtra("name") ?: "", 15f))
        root.addView(label("Swipe left or right to move back or forward", 13f))
        view = VideoView(this)
        val area = FrameLayout(this)
        area.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        area.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                downX = e.x
                downPosition = view.currentPosition
            } else if (e.action == MotionEvent.ACTION_MOVE) {
                // A full-width swipe moves two minutes.
                seek(downPosition + ((e.x - downX) / v.width * 120_000).toInt())
            }
            true
        }
        root.addView(area, LinearLayout.LayoutParams(-1, 0, 1f))
        time = label("", 18f)
        root.addView(time)
        bar = SeekBar(this)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) seek(p) }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        root.addView(bar)
        val row = LinearLayout(this)
        row.addView(button("−10 sec") { seek(view.currentPosition - 10_000) })
        row.addView(button("Play / Pause") { if (view.isPlaying) view.pause() else view.start() })
        row.addView(button("+10 sec") { seek(view.currentPosition + 10_000) })
        root.addView(row)
        view.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "This recording could not be played.", Toast.LENGTH_LONG).show()
            true
        }
        view.setVideoURI(uri)
    }

    override fun onResume() {
        super.onResume()
        view.seekTo(position)
        if (wasPlaying) view.start()
        refresh.run()
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        position = view.currentPosition
        wasPlaying = view.isPlaying
        view.pause()
        super.onPause()
    }
}
