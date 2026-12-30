package com.example.droppit

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.droppit.core.NameGenerator
import com.example.droppit.core.Peer
import com.example.droppit.network.NsdDiscoveryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var tvIdentity: TextView
    private lateinit var devicesContainer: LinearLayout
    private lateinit var scrollLog: ScrollView
    private lateinit var tvLog: TextView

    private lateinit var deviceName: String
    private lateinit var nsdManager: NsdDiscoveryManager

    private val peers = LinkedHashMap<String, Peer>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val pad = (16 * resources.displayMetrics.density).toInt()
            v.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad)
            insets
        }

        tvIdentity = findViewById(R.id.tvIdentity)
        devicesContainer = findViewById(R.id.devicesContainer)
        scrollLog = findViewById(R.id.scrollLog)
        tvLog = findViewById(R.id.tvLog)

        deviceName = savedInstanceState?.getString(KEY_DEVICE_NAME) ?: NameGenerator.generate()
        tvIdentity.text = "Name: $deviceName\nPort: $DISCOVERY_TEST_PORT (placeholder)"

        nsdManager = NsdDiscoveryManager(applicationContext).apply {
            onPeerFound = { peer ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    peers[peer.name] = peer
                    renderPeers()
                }
            }
            onPeerLost = { name ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (peers.remove(name) != null) {
                        renderPeers()
                    }
                }
            }
            onLog = { msg -> appendLog(msg) }
        }

        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            tvLog.text = ""
        }

        renderPeers()
    }

    override fun onStart() {
        super.onStart()
        nsdManager.startRegistration(deviceName, DISCOVERY_TEST_PORT)
        nsdManager.startDiscovery()
    }

    override fun onStop() {
        nsdManager.stopAll()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DEVICE_NAME, deviceName)
    }

    private fun renderPeers() {
        devicesContainer.removeAllViews()

        if (peers.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No devices found yet"
                setPadding(8, 12, 8, 12)
            }
            devicesContainer.addView(empty)
            return
        }

        for (peer in peers.values) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 6, 0, 6)
            }

            val info = TextView(this).apply {
                text = "${peer.name}\n${peer.host}:${peer.port}"
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }

            val sendButton = Button(this).apply {
                text = "Send \"hello\""
                setOnClickListener {
                    appendLog("TCP not added yet (target: ${peer.name} at ${peer.host}:${peer.port})")
                }
            }

            row.addView(info)
            row.addView(sendButton)
            devicesContainer.addView(row)
        }
    }

    private fun appendLog(message: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val timestamp = timeFormat.format(Date())
            val line = "[$timestamp] $message\n"
            tvLog.append(line)
            scrollLog.post {
                scrollLog.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    companion object {
        private const val KEY_DEVICE_NAME = "device_name"
        // NSD requires a port > 0 to register; replaced with the real ServerSocket port when TCP is added.
        private const val DISCOVERY_TEST_PORT = 45678
    }
}
