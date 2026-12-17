package com.torrent.ratiobooster

import android.content.Intent
import android.os.Bundle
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
                    ContextCompat.startForegroundService(this, Intent(this, TorrentService::class.java))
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
        // Downloads use app-specific storage, so no broad storage permission is needed.
        ContextCompat.startForegroundService(this, Intent(this, TorrentService::class.java))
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
