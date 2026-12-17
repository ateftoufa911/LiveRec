package com.liverec.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.liverec.app.databinding.ActivityMainBinding
import com.liverec.app.engine.EngineManager
import com.liverec.app.engine.LiveRecorder
import com.liverec.app.engine.StreamResolver
import com.liverec.app.model.RecordingEntry
import com.liverec.app.ui.RecordingAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var recordingAdapter: RecordingAdapter
    private lateinit var liveRecorder: LiveRecorder

    private val recordings = mutableListOf<RecordingEntry>()
    private var recordingJob: Job? = null
    private var isRecording = false
    private var wakeLock: PowerManager.WakeLock? = null

    private var selectedFolderUri: Uri? = null
    private var pendingLegacyStart: (() -> Unit)? = null

    private val resolutionOptions = listOf(
        "Meilleure (H.264)" to 0,
        "1080p (H.264)" to 1080,
        "720p (H.264)" to 720,
        "480p (H.264)" to 480,
        "360p (H.264)" to 360
    )

    private val prefs by lazy { getSharedPreferences("liverec_prefs", Context.MODE_PRIVATE) }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
                selectedFolderUri = uri
                prefs.edit().putString(KEY_FOLDER_URI, uri.toString()).apply()
                binding.tvFolderPath.text = describeFolderUri(uri)
            }
        }

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                pendingLegacyStart?.invoke()
            } else {
                Toast.makeText(
                    this,
                    "Permission refusée. Choisissez un dossier personnalisé.",
                    Toast.LENGTH_LONG
                ).show()
            }
            pendingLegacyStart = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        liveRecorder = LiveRecorder(this)
        selectedFolderUri = prefs.getString(KEY_FOLDER_URI, null)?.let { Uri.parse(it) }
        binding.tvFolderPath.text = describeFolderUri(selectedFolderUri)

        setupSpinner()
        setupRecyclerView()
        setupListeners()
        handleIncomingIntent(intent)

        lifecycleScope.launch {
            binding.tvStatus.text = "Initialisation de yt-dlp et FFmpeg…"
            runCatching { EngineManager.ensureInitialized(this@MainActivity) }
                .onSuccess { binding.tvStatus.text = getString(R.string.status_ready) }
                .onFailure { err ->
                    binding.tvStatus.text = "Erreur d'initialisation : ${err.localizedMessage}"
                }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        if (isRecording) {
            liveRecorder.stopGracefully()
        }
        releaseWakeLock()
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
            if (shared.isNotBlank()) {
                binding.etStreamUrl.setText(shared)
            }
        }
    }

    private fun setupSpinner() {
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            resolutionOptions.map { it.first }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spResolution.adapter = adapter
        binding.spResolution.setSelection(2) // Défaut: 720p (H.264)
    }

    private fun setupRecyclerView() {
        recordingAdapter = RecordingAdapter { entry ->
            openRecording(entry)
        }
        binding.rvRecordings.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = recordingAdapter
        }
    }

    private fun setupListeners() {
        binding.btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (text.isNotBlank()) {
                binding.etStreamUrl.setText(text.trim())
            } else {
                Toast.makeText(this, "Presse-papiers vide", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnUpdate.setOnClickListener {
            binding.btnUpdate.isEnabled = false
            binding.tvStatus.text = "Mise à jour de yt-dlp…"
            lifecycleScope.launch {
                runCatching { EngineManager.updateYtDlp(this@MainActivity) }
                    .onSuccess { msg ->
                        binding.tvStatus.text = msg
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { err ->
                        binding.tvStatus.text = "Échec MàJ : ${err.localizedMessage}"
                    }
                binding.btnUpdate.isEnabled = true
            }
        }

        binding.btnFolder.setOnClickListener {
            folderPickerLauncher.launch(selectedFolderUri)
        }

        binding.btnRecToggle.setOnClickListener {
            if (isRecording) {
                stopRecording()
            } else {
                prepareAndStartRecording()
            }
        }
    }

    private fun prepareAndStartRecording() {
        val rawUrl = binding.etStreamUrl.text?.toString()?.trim().orEmpty()
        if (rawUrl.isBlank()) {
            binding.tilUrl.error = "Veuillez coller l'URL d'un live stream"
            return
        }
        binding.tilUrl.error = null

        if (selectedFolderUri == null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingLegacyStart = { beginRecording(rawUrl) }
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        beginRecording(rawUrl)
    }

    private fun beginRecording(rawUrl: String) {
        val maxHeight = resolutionOptions[binding.spResolution.selectedItemPosition].second
        setRecordingUiState(true)
        acquireWakeLock()

        binding.cardLiveStats.visibility = View.VISIBLE
        binding.tvTimer.text = "00:00:00"
        binding.tvRecordingName.text = rawUrl
        binding.tvFfmpegMetrics.text = "Résolution du flux live…"
        binding.tvStatus.text = "Analyse de l'URL du live…"

        recordingJob = lifecycleScope.launch {
            try {
                val resolved = StreamResolver.resolveLiveStream(
                    context = this@MainActivity,
                    rawUrl = rawUrl,
                    maxHeight = maxHeight
                )

                binding.tvRecordingName.text = resolved.title
                binding.tvFfmpegMetrics.text = "Démarrage de l'encodage MP4 H.264…"
                binding.tvStatus.text = "Enregistrement en direct en cours…"

                val entry = liveRecorder.recordStream(
                    stream = resolved,
                    maxHeight = maxHeight,
                    targetTreeUri = selectedFolderUri
                ) { metrics ->
                    runOnUiThread {
                        val mb = metrics.sizeBytes / (1024.0 * 1024.0)
                        binding.tvTimer.text = metrics.timeText
                        binding.tvFfmpegMetrics.text = String.format(
                            "Taille : %.1f Mo  •  Débit : %s  •  FPS : %s",
                            mb,
                            metrics.bitrateText,
                            metrics.fpsText
                        )
                    }
                }

                recordings.add(0, entry)
                recordingAdapter.submitList(recordings.toList())
                binding.tvEmpty.visibility = View.GONE

                val msg = "Enregistré : ${entry.fileName} (${entry.destinationLabel})"
                binding.tvStatus.text = msg
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            } catch (_: CancellationException) {
                binding.tvStatus.text = "Enregistrement interrompu."
            } catch (e: Exception) {
                val errMsg = "Erreur : ${e.localizedMessage}"
                binding.tvStatus.text = errMsg
                Toast.makeText(this@MainActivity, errMsg, Toast.LENGTH_LONG).show()
            } finally {
                releaseWakeLock()
                setRecordingUiState(false)
                binding.cardLiveStats.visibility = View.GONE
            }
        }
    }

    private fun stopRecording() {
        binding.btnRecToggle.isEnabled = false
        binding.tvStatus.text = "Finalisation du fichier MP4 H.264…"
        binding.tvFfmpegMetrics.text = "Arrêt propre de FFmpeg…"
        liveRecorder.stopGracefully()
    }

    private fun setRecordingUiState(recording: Boolean) {
        isRecording = recording
        binding.btnRecToggle.isEnabled = true
        binding.etStreamUrl.isEnabled = !recording
        binding.spResolution.isEnabled = !recording
        binding.btnFolder.isEnabled = !recording
        binding.btnPaste.isEnabled = !recording

        if (recording) {
            binding.btnRecToggle.text = getString(R.string.btn_stop)
            binding.btnRecToggle.setBackgroundColor(
                ContextCompat.getColor(this, R.color.primary)
            )
        } else {
            binding.btnRecToggle.text = getString(R.string.btn_rec)
            binding.btnRecToggle.setBackgroundColor(
                ContextCompat.getColor(this, R.color.rec_red)
            )
        }
    }

    private fun openRecording(entry: RecordingEntry) {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(entry.contentUri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(viewIntent) }.onFailure {
            Toast.makeText(this, "Aucun lecteur vidéo trouvé.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun describeFolderUri(uri: Uri?): String {
        if (uri == null) return "Dossier : Téléchargements / LiveRec (par défaut)"
        val doc = DocumentFile.fromTreeUri(this, uri)
        return doc?.name?.let { "Dossier : $it" } ?: "Dossier personnalisé"
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveRec::RecordingLock")
            .apply { acquire(6 * 60 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    companion object {
        private const val KEY_FOLDER_URI = "folder_uri"
    }
}
