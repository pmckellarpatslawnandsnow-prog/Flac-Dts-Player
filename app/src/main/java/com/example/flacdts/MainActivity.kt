package com.example.flacdts

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton

class MainActivity : AppCompatActivity() {

    private var service: PlayerService? = null
    private val pendingUris = mutableListOf<Uri>()
    private val ui = Handler(Looper.getMainLooper())
    private var userSeeking = false
    private var shownError: String? = null

    private lateinit var title: TextView
    private lateinit var elapsed: TextView
    private lateinit var total: TextView
    private lateinit var seek: SeekBar
    private lateinit var playPause: ImageButton
    private lateinit var empty: TextView
    private val adapter = TrackAdapter()

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            uris.forEach { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            addUris(uris, playNow = false)
        }

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as PlayerService.LocalBinder).service
            service = s
            s.onStateChanged = { render() }
            if (pendingUris.isNotEmpty()) {
                s.addTracks(pendingUris.map { Track.from(this@MainActivity, it) }, playFirstAdded = true)
                pendingUris.clear()
            }
            render()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            renderProgress()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        title = findViewById(R.id.nowPlaying)
        elapsed = findViewById(R.id.elapsed)
        total = findViewById(R.id.total)
        seek = findViewById(R.id.seek)
        playPause = findViewById(R.id.playPause)
        empty = findViewById(R.id.empty)

        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
        }

        findViewById<ExtendedFloatingActionButton>(R.id.addFiles).setOnClickListener {
            // */* because many file managers label .dts as application/octet-stream.
            pickFiles.launch(arrayOf("*/*"))
        }
        playPause.setOnClickListener { service?.togglePlayPause() }
        findViewById<ImageButton>(R.id.next).setOnClickListener { service?.next() }
        findViewById<ImageButton>(R.id.prev).setOnClickListener { service?.previous() }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) elapsed.text = fmt(progress.toLong())
            }
            override fun onStartTrackingTouch(sb: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                userSeeking = false
                service?.seekTo(sb.progress.toLong())
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        handleViewIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
    }

    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { addUris(listOf(it), playNow = true) }
        }
    }

    private fun addUris(uris: List<Uri>, playNow: Boolean) {
        if (uris.isEmpty()) return
        val s = service
        if (s == null) pendingUris += uris
        else s.addTracks(uris.map { Track.from(this, it) }, playFirstAdded = playNow)
    }

    override fun onStart() {
        super.onStart()
        val i = Intent(this, PlayerService::class.java)
        startService(i) // keep running after the activity unbinds
        bindService(i, connection, Context.BIND_AUTO_CREATE)
        ui.post(ticker)
    }

    override fun onStop() {
        ui.removeCallbacks(ticker)
        service?.onStateChanged = null
        unbindService(connection)
        service = null
        super.onStop()
    }

    // ---- rendering --------------------------------------------------------

    private fun render() {
        val s = service ?: return
        title.text = s.currentTrack?.title ?: getString(R.string.nothing_playing)
        playPause.setImageResource(if (s.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        playPause.contentDescription = getString(if (s.isPlaying) R.string.pause else R.string.play)
        empty.visibility = if (s.playlist.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
        s.lastError?.let {
            if (it != shownError) {
                shownError = it
                Toast.makeText(this, it, Toast.LENGTH_LONG).show()
            }
        }
        renderProgress()
    }

    private fun renderProgress() {
        val s = service ?: return
        val dur = s.durationMs
        seek.max = dur.toInt().coerceAtLeast(1)
        seek.isEnabled = dur > 0
        total.text = fmt(dur)
        if (!userSeeking) {
            seek.progress = s.positionMs.toInt()
            elapsed.text = fmt(s.positionMs)
        }
    }

    private fun fmt(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val sec = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    // ---- playlist list ----------------------------------------------------

    private inner class TrackAdapter : RecyclerView.Adapter<TrackAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.trackName)
            val format: TextView = v.findViewById(R.id.trackFormat)
            val remove: ImageButton = v.findViewById(R.id.remove)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_track, parent, false))

        override fun getItemCount() = service?.playlist?.size ?: 0

        override fun onBindViewHolder(h: VH, position: Int) {
            val s = service ?: return
            val t = s.playlist[position]
            h.name.text = t.title
            h.format.text = t.title.substringAfterLast('.', "").uppercase()
            val current = position == s.currentIndex
            h.itemView.isActivated = current
            h.name.setTypeface(null, if (current) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            h.itemView.setOnClickListener { service?.playIndex(h.bindingAdapterPosition) }
            h.remove.setOnClickListener { service?.removeTrack(h.bindingAdapterPosition) }
        }
    }
}
