package com.torrent.ratiobooster

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.torrent.ratiobooster.databinding.ActivityMainBinding
import com.torrent.ratiobooster.engine.TorrentService
import com.torrent.ratiobooster.engine.enqueueMagnet
import com.torrent.ratiobooster.engine.parseMagnetLink
import android.widget.Toast
import com.torrent.ratiobooster.ui.DashboardFragment
import com.torrent.ratiobooster.ui.SettingsFragment
import com.torrent.ratiobooster.ui.RssFragment
import com.torrent.ratiobooster.ui.TorrentListFragment
import com.torrent.ratiobooster.worker.RatioBoosterWorker
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val dashboardFragment = DashboardFragment()
    private val torrentListFragment = TorrentListFragment()
    private val settingsFragment = SettingsFragment()
    private val rssFragment = RssFragment()
    private var askedForStorage = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        scheduleBackgroundWorker()

        if (savedInstanceState == null) {
            replaceFragment(dashboardFragment)
            handleMagnetIntent(intent)
        }

        binding.bottomNavigation.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_dashboard -> {
                    replaceFragment(dashboardFragment)
                    true
                }
                R.id.nav_torrents -> {
                    replaceFragment(torrentListFragment)
                    true
                }

                R.id.nav_rss -> {
                    replaceFragment(rssFragment)
                    true
                }

                R.id.nav_settings -> {
                    replaceFragment(settingsFragment)
                    true
                }
                else -> false
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleMagnetIntent(intent)
    }

    private fun handleMagnetIntent(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val value = intent.dataString ?: return
        intent.data = null
        val link = try {
            parseMagnetLink(value)
        } catch (_: Exception) {
            Toast.makeText(this, "Invalid magnet link", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Add magnet link")
            .setMessage(link.title)
            .setPositiveButton("Add") { _, _ ->
                if (enqueueMagnet(this, value)) {
                    if (hasStorageAccess()) ContextCompat.startForegroundService(this, Intent(this, TorrentService::class.java))
                    Toast.makeText(this, "Magnet added", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Torrent already in list", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (hasStorageAccess()) {
            ContextCompat.startForegroundService(this, Intent(this, TorrentService::class.java))
        } else if (!askedForStorage) {
            askedForStorage = true
            AlertDialog.Builder(this)
                .setMessage("Allow storage access to download torrents to your chosen directory.")
                .setPositiveButton("Allow") { _, _ ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    } else {
                        requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            ContextCompat.startForegroundService(this, Intent(this, TorrentService::class.java))
        }
    }

    private fun scheduleBackgroundWorker() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val workRequest = PeriodicWorkRequestBuilder<RatioBoosterWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
            "RatioBoosterWorkerTask",
            ExistingPeriodicWorkPolicy.KEEP,
            workRequest
        )
    }

    private fun replaceFragment(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }
}
