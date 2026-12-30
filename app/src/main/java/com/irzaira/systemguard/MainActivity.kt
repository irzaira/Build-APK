package com.irzaira.systemguard

import android.os.Bundle
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val status = findViewById<TextView>(R.id.status)
        val target = findViewById<Spinner>(R.id.target)

        fun refresh(cmd: String = "") = thread {
            val text = if (!Shell.isRoot()) "Akses root ditolak" else {
                if (cmd.isNotEmpty()) Shell.run(cmd)
                "Root: OK\n" +
                "system_server PID: ${Shell.run("pidof system_server")}\n" +
                "Min Hz: ${Shell.run("settings get system min_refresh_rate")}\n" +
                "Peak Hz: ${Shell.run("settings get system peak_refresh_rate")}"
            }
            runOnUiThread { status.text = text }
        }

        findViewById<Button>(R.id.apply).setOnClickListener {
            val hz = target.selectedItem.toString()
            refresh("settings put system min_refresh_rate $hz; settings put system peak_refresh_rate $hz")
        }
        findViewById<Button>(R.id.reset).setOnClickListener {
            refresh("settings delete system min_refresh_rate; settings delete system peak_refresh_rate")
        }
        refresh()
    }
}
