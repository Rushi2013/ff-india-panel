package com.ffindia.panel

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ffindia.panel.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var rootOk = false
    private var gameInstalled = false
    private var gamePid: Int? = null
    private var refreshing = false

    private val overlayLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshStatus() }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            @Suppress("DEPRECATION")
            view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }

        binding.btnOverlay.setOnClickListener { openOverlaySettings() }
        binding.btnStart.setOnClickListener { startPanel() }
        binding.btnRestore.setOnClickListener { restoreMemory() }
        binding.btnStop.setOnClickListener { stopPanel() }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        observeEngine()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun observeEngine() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Engine.state.collect { state ->
                    val suffix = if (state.busy && state.progress >= 0) " • ${state.progress}%" else ""
                    binding.txtEngine.text = "ENGINE: ${state.message.replace("\n", " • ")}$suffix"
                    if (!state.busy) {
                        gamePid = if (state.pid > 0) state.pid else null
                        updateGameRow()
                    }
                }
            }
        }
    }

    private fun refreshStatus() {
        if (refreshing) return
        refreshing = true
        lifecycleScope.launch {
            val root = withContext(Dispatchers.IO) { Root.isRooted() }
            val pid = withContext(Dispatchers.IO) { Root.findGamePid() }
            val installed = isGameInstalled()
            val overlay = Settings.canDrawOverlays(this@MainActivity)

            rootOk = root
            gamePid = pid
            gameInstalled = installed
            refreshing = false

            binding.statusRoot.text = if (root) "GRANTED" else "ROOTLESS MODE"
            binding.statusRoot.setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (root) R.color.accent else R.color.warning
                )
            )
            binding.dotRoot.setBackgroundResource(
                if (root) R.drawable.bg_dot_on else R.drawable.bg_dot_warn
            )

            binding.statusOverlay.text = if (overlay) "GRANTED" else "NOT GRANTED"
            binding.statusOverlay.setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (overlay) R.color.accent else R.color.warning
                )
            )
            binding.dotOverlay.setBackgroundResource(
                if (overlay) R.drawable.bg_dot_on else R.drawable.bg_dot_warn
            )
            binding.btnOverlay.visibility = if (overlay) View.GONE else View.VISIBLE

            updateGameRow()

            binding.btnStart.isEnabled = true
            binding.btnStart.text =
                if (OverlayService.running) "PANEL RUNNING • OPEN FREE FIRE" else "START FLOATING PANEL"
            binding.btnStop.isEnabled = OverlayService.running

            withContext(Dispatchers.IO) { runCatching { Engine.refreshProcess() } }
        }
    }

    private fun updateGameRow() {
        val pid = gamePid
        when {
            pid != null && pid > 0 -> {
                binding.statusGame.text = "PID $pid"
                binding.statusGame.setTextColor(ContextCompat.getColor(this, R.color.accent))
                binding.dotGame.setBackgroundResource(R.drawable.bg_dot_on)
            }
            gameInstalled -> {
                binding.statusGame.text = "NOT RUNNING"
                binding.statusGame.setTextColor(ContextCompat.getColor(this, R.color.muted))
                binding.dotGame.setBackgroundResource(R.drawable.bg_dot_off)
            }
            else -> {
                binding.statusGame.text = "NOT INSTALLED"
                binding.statusGame.setTextColor(ContextCompat.getColor(this, R.color.warning))
                binding.dotGame.setBackgroundResource(R.drawable.bg_dot_warn)
            }
        }
    }

    private fun isGameInstalled(): Boolean =
        Root.GAME_PACKAGES.any { pkg ->
            try {
                packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: Throwable) {
                false
            }
        }

    private fun launchGame(): Boolean {
        for (pkg in Root.GAME_PACKAGES) {
            val intent = try {
                packageManager.getLaunchIntentForPackage(pkg)
            } catch (_: Throwable) {
                null
            } ?: continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            return try {
                startActivity(intent)
                true
            } catch (_: Throwable) {
                false
            }
        }
        return false
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayLauncher.launch(intent)
    }

    private fun startPanel() {
        if (!Settings.canDrawOverlays(this)) {
            openOverlaySettings()
            return
        }
        if (!gameInstalled) {
            Toast.makeText(this, "Free Fire India is not installed.", Toast.LENGTH_LONG).show()
            return
        }

        val intent = Intent(this, OverlayService::class.java)
        ContextCompat.startForegroundService(this, intent)
        binding.btnStart.postDelayed({
            val launched = launchGame()
            if (launched) {
                Toast.makeText(
                    this,
                    "Panel started. Free Fire India is opening — tap the FF bubble.",
                    Toast.LENGTH_LONG
                ).show()
                moveTaskToBack(true)
            } else {
                Toast.makeText(
                    this,
                    "Panel started, but the game could not launch. Open Free Fire India manually.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }, 450)
    }

    private fun restoreMemory() {
        lifecycleScope.launch {
            Engine.restoreAll("MANUAL RESTORE")
            Toast.makeText(this@MainActivity, "Original memory restored.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPanel() {
        stopService(Intent(this, OverlayService::class.java))
        binding.btnStart.postDelayed({
            refreshStatus()
        }, 500)
    }
}
