package com.lukeyscho.rawtracker.ui

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lukeyscho.rawtracker.BuildConfig
import com.lukeyscho.rawtracker.R
import com.lukeyscho.rawtracker.model.RunState
import com.lukeyscho.rawtracker.strava.StravaManager
import com.google.gson.Gson
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class HistoryActivity : AppCompatActivity() {

    private lateinit var stravaManager: StravaManager
    private lateinit var adapter: HistoryAdapter
    private val uploadingTimestamps = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)

        stravaManager = StravaManager(applicationContext)

        val recyclerView = findViewById<RecyclerView>(R.id.historyRecyclerView)
        recyclerView.layoutManager = LinearLayoutManager(this)

        val container = findViewById<View>(R.id.historyContainer)
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            // Use getInsetsIgnoringVisibility for stable layout
            val systemBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(
                top = systemBars.top + (16 * resources.displayMetrics.density).toInt(),
                bottom = systemBars.bottom + (16 * resources.displayMetrics.density).toInt()
            )
            insets
        }

        val runFiles = getSortedRunFiles()
        findViewById<TextView>(R.id.emptyText).visibility =
            if (runFiles.isEmpty()) View.VISIBLE else View.GONE
        adapter = HistoryAdapter(
            jsonFiles = runFiles,
            onShareClick = { file -> shareFitFile(file) },
            stravaState = { file -> stravaButtonState(file) },
            onStravaClick = { file -> onStravaClicked(file) }
        )
        recyclerView.adapter = adapter

        // OAuth redirect can arrive in a fresh instance if the old one was killed
        // while the browser was in the foreground.
        intent?.data?.let { handleOAuthRedirect(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let { handleOAuthRedirect(it) }
    }

    // ==================== Strava ====================

    enum class StravaButtonState { CONNECT, POST, UPLOADING, POSTED }

    private fun runTimestamp(jsonFile: File): String =
        jsonFile.name.removePrefix("run_").removeSuffix(".json")

    private fun fitFileFor(jsonFile: File): File =
        File(filesDir, "run_${runTimestamp(jsonFile)}.fit")

    private fun stravaButtonState(jsonFile: File): StravaButtonState {
        val timestamp = runTimestamp(jsonFile)
        return when {
            stravaManager.isPosted(timestamp) -> StravaButtonState.POSTED
            uploadingTimestamps.contains(timestamp) -> StravaButtonState.UPLOADING
            stravaManager.isConnected -> StravaButtonState.POST
            else -> StravaButtonState.CONNECT
        }
    }

    private fun onStravaClicked(jsonFile: File) {
        val timestamp = runTimestamp(jsonFile)
        if (stravaManager.isPosted(timestamp) || uploadingTimestamps.contains(timestamp)) return

        if (BuildConfig.STRAVA_CLIENT_ID.isBlank() || BuildConfig.STRAVA_CLIENT_ID == "YOUR_CLIENT_ID") {
            Toast.makeText(
                this,
                "Strava API credentials missing — add strava.clientId/clientSecret to local.properties",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (!fitFileFor(jsonFile).exists()) {
            Toast.makeText(this, "FIT file not found", Toast.LENGTH_SHORT).show()
            return
        }

        if (stravaManager.isConnected) {
            uploadToStrava(jsonFile)
        } else {
            // Remember which run to post, then send the user to Strava's login page.
            // The redirect lands back here via onNewIntent.
            stravaManager.pendingUploadTimestamp = runTimestamp(jsonFile)
            startActivity(Intent(Intent.ACTION_VIEW, stravaManager.authorizationUrl()))
        }
    }

    private fun handleOAuthRedirect(uri: Uri) {
        if (uri.scheme != "rawtracker") return
        intent = intent.apply { data = null } // consume so rotation doesn't replay it

        if (uri.getQueryParameter("error") != null) {
            stravaManager.pendingUploadTimestamp = null
            Toast.makeText(this, "Strava connection cancelled", Toast.LENGTH_LONG).show()
            return
        }
        val code = uri.getQueryParameter("code") ?: return
        val grantedScope = uri.getQueryParameter("scope").orEmpty()
        if (!grantedScope.contains("activity:write")) {
            stravaManager.pendingUploadTimestamp = null
            Toast.makeText(
                this,
                "Upload permission not granted — reconnect and keep \"Upload your activities\" checked",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        lifecycleScope.launch {
            val error = stravaManager.exchangeCode(code)
            if (error != null) {
                Toast.makeText(this@HistoryActivity, "Strava connection failed: $error", Toast.LENGTH_LONG).show()
                return@launch
            }
            val who = stravaManager.athleteName?.let { " as $it" } ?: ""
            Toast.makeText(this@HistoryActivity, "Connected to Strava$who", Toast.LENGTH_LONG).show()
            adapter.notifyDataSetChanged() // CONNECT -> POST on every row

            // Finish the upload the user originally tapped.
            val pending = stravaManager.pendingUploadTimestamp
            stravaManager.pendingUploadTimestamp = null
            if (pending != null) {
                getSortedRunFiles().find { runTimestamp(it) == pending }?.let { uploadToStrava(it) }
            }
        }
    }

    private fun uploadToStrava(jsonFile: File) {
        val timestamp = runTimestamp(jsonFile)
        uploadingTimestamps.add(timestamp)
        adapter.notifyFileChanged(jsonFile)

        lifecycleScope.launch {
            val result = stravaManager.uploadActivity(fitFileFor(jsonFile), timestamp)
            uploadingTimestamps.remove(timestamp)
            adapter.notifyFileChanged(jsonFile)

            val message = when (result) {
                is StravaManager.UploadResult.Success -> "✓ Posted to Strava"
                is StravaManager.UploadResult.Duplicate -> "✓ ${result.message}"
                is StravaManager.UploadResult.Failure -> "Strava upload failed: ${result.message}"
                is StravaManager.UploadResult.NotConnected -> "Strava connection expired — tap again to reconnect"
            }
            Toast.makeText(this@HistoryActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    // ==================== Share ====================

    private fun getSortedRunFiles(): List<File> {
        return (filesDir.listFiles { _, name -> name.endsWith(".json") } ?: emptyArray())
            .sortedByDescending { it.name }
            .toList()
    }

    private fun shareFitFile(jsonFile: File) {
        val timestamp = runTimestamp(jsonFile)
        val fitFile = fitFileFor(jsonFile)

        if (!fitFile.exists()) {
            Toast.makeText(this, "FIT file not found", Toast.LENGTH_SHORT).show()
            return
        }

        val uri: Uri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            fitFile
        )

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_SUBJECT, "RawTracker Activity: $timestamp")
            putExtra(Intent.EXTRA_TEXT, "Attached is my .fit activity file from RawTracker.")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        startActivity(Intent.createChooser(intent, "Share .fit file via..."))
    }

    class HistoryAdapter(
        private val jsonFiles: List<File>,
        private val onShareClick: (File) -> Unit,
        private val stravaState: (File) -> StravaButtonState,
        private val onStravaClick: (File) -> Unit
    ) : RecyclerView.Adapter<HistoryAdapter.ViewHolder>() {

        private val gson = Gson()

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val dateText: TextView = view.findViewById(R.id.dateText)
            val distanceText: TextView = view.findViewById(R.id.distanceText)
            val timeText: TextView = view.findViewById(R.id.timeText)
            val paceText: TextView = view.findViewById(R.id.paceText)
            val shareButton: TextView = view.findViewById(R.id.shareButton)
            val stravaButton: Button = view.findViewById(R.id.stravaButton)
            val stravaConnectButton: ImageButton = view.findViewById(R.id.stravaConnectButton)
        }

        fun notifyFileChanged(file: File) {
            val index = jsonFiles.indexOf(file)
            if (index >= 0) notifyItemChanged(index)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_run_history, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val file = jsonFiles[position]
            val run = try {
                gson.fromJson(file.readText(), RunState::class.java)
            } catch (e: Exception) {
                null
            } ?: return

            val timestamp = run.breadcrumbs.firstOrNull()?.timestamp ?: 0L
            val sdf = SimpleDateFormat("EEE, MMM d, yyyy HH:mm", Locale.getDefault())

            holder.dateText.text = if (timestamp > 0) sdf.format(Date(timestamp)) else "Unknown Date"
            holder.distanceText.text = "${RunState.formatDistance(run.totalDistanceMeters)} km"
            holder.timeText.text = RunState.formatTime(run.totalElapsedMs)
            holder.paceText.text = "${RunState.formatPace(run.totalPaceSecPerKm)} /km"

            holder.shareButton.setOnClickListener { onShareClick(file) }

            bindStravaButton(holder, stravaState(file))
            holder.stravaButton.setOnClickListener { onStravaClick(file) }
            holder.stravaConnectButton.setOnClickListener { onStravaClick(file) }
        }

        private fun bindStravaButton(holder: ViewHolder, state: StravaButtonState) {
            // Not connected -> the official "Connect with Strava" image button
            // (Strava brand guidelines); connected -> the compact text button.
            holder.stravaConnectButton.visibility =
                if (state == StravaButtonState.CONNECT) View.VISIBLE else View.GONE
            holder.stravaButton.visibility =
                if (state == StravaButtonState.CONNECT) View.GONE else View.VISIBLE

            when (state) {
                StravaButtonState.CONNECT -> Unit
                StravaButtonState.POST -> {
                    holder.stravaButton.text = "POST TO STRAVA"
                    holder.stravaButton.isEnabled = true
                    holder.stravaButton.alpha = 1f
                    holder.stravaButton.backgroundTintList = android.content.res.ColorStateList.valueOf(STRAVA_ORANGE)
                }
                StravaButtonState.UPLOADING -> {
                    holder.stravaButton.text = "UPLOADING…"
                    holder.stravaButton.isEnabled = false
                    holder.stravaButton.alpha = 0.55f
                    holder.stravaButton.backgroundTintList = android.content.res.ColorStateList.valueOf(STRAVA_ORANGE)
                }
                StravaButtonState.POSTED -> {
                    holder.stravaButton.text = "POSTED ✓"
                    holder.stravaButton.isEnabled = false
                    holder.stravaButton.alpha = 1f
                    holder.stravaButton.backgroundTintList = android.content.res.ColorStateList.valueOf(POSTED_GREEN)
                }
            }
        }

        override fun getItemCount() = jsonFiles.size

        companion object {
            private val STRAVA_ORANGE = Color.parseColor("#FC4C02")
            private val POSTED_GREEN = Color.parseColor("#2E7D32")
        }
    }
}
