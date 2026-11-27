package com.example.mxdlna

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 28)
        }
        val title = TextView(this).apply {
            text = "MX DLNA Receiver\n\nStart the receiver, then select this device in BubbleUPnP on your phone."
            textSize = 20f
        }
        val start = Button(this).apply {
            text = "Start DLNA Receiver"
            setOnClickListener {
                startService(Intent(this@MainActivity, ReceiverService::class.java))
                title.text = "Receiver service started. Keep the TV and phone on the same hotspot. Select “MX DLNA Receiver” in BubbleUPnP."
            }
        }
        val stop = Button(this).apply {
            text = "Stop Receiver"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ReceiverService::class.java))
                title.text = "Receiver stopped."
            }
        }
        layout.addView(title); layout.addView(start); layout.addView(stop)
        setContentView(layout)
    }
}
