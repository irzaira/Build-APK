package com.irzaira.systemguard

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private lateinit var logView: TextView
    private lateinit var startBtn: Button
    private lateinit var targetSpinner: Spinner
    private val handler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private var controller: Controller? = null

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        setContentView(R.layout.activity_main)
        logView = findViewById(R.id.log)
        startBtn = findViewById(R.id.start)
        targetSpinner = findViewById(R.id.target)
        targetSpinner.adapter = ArrayAdapter.createFromResource(
            this, R.array.targets, android.R.layout.simple_spinner_item
        )
        startBtn.setOnClickListener { if (running.get()) stop() else start() }
    }

    private fun log(msg: String) { handler.post { logView.append("$msg\n") } }

    private fun start() {
        val target = (targetSpinner.selectedItem as String).toInt()
        running.set(true)
        startBtn.text = "STOP"
        logView.text = ""
        log("[*] starting target=${target}fps")
        val ctrl = Controller(this, target) { log(it) }
        controller = ctrl
        Thread {
            try { ctrl.runLoop() }
            catch (e: Exception) { log("[!] err: ${e.message}") }
            finally {
                running.set(false)
                handler.post { startBtn.text = "START" }
            }
        }.start()
    }

    private fun stop() {
        running.set(false)
        controller?.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller?.cancel()
    }
}
