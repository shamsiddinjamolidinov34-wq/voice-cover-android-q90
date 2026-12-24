package com.uz.voicecover.ui

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.uz.voicecover.audio.AudioPlayer
import com.uz.voicecover.audio.VoiceRecorder
import com.uz.voicecover.data.CoverApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class CoverUiState(
    val serverUrl: String = "",
    val serverStatus: String = "Colab URL kiritilmagan",
    val voiceFile: File? = null,
    val voiceDisplayName: String? = null,
    val songFile: File? = null,
    val songDisplayName: String? = null,
    val isRecording: Boolean = false,
    val pitchShift: Int = 0,
    val vocalVolume: Float = 1.0f,
    val isProcessing: Boolean = false,
    val progress: Int = 0,
    val stageText: String = "",
    val resultFile: File? = null,
    val isPlayingResult: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

class CoverViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("voicecover_prefs", Context.MODE_PRIVATE)
    private val api = CoverApiClient()
    private val recorder = VoiceRecorder(application)
    private val player = AudioPlayer()
    private var pollJob: Job? = null

    private val savedUrl = prefs.getString("server_url", "").orEmpty()

    private val _uiState = MutableStateFlow(
        CoverUiState(
            serverUrl = savedUrl,
            serverStatus = if (savedUrl.isBlank()) "Colab URL kiritilmagan" else "Tekshirilmagan"
        )
    )
    val uiState: StateFlow<CoverUiState> = _uiState.asStateFlow()

    init {
        if (savedUrl.isNotBlank()) {
            checkServer()
        }
    }

    fun updateServerUrl(url: String) {
        val cleaned = url.trim().trimEnd('/')
        prefs.edit().putString("server_url", cleaned).apply()
        _uiState.update { it.copy(serverUrl = cleaned, serverStatus = "Tekshirilmagan") }
    }

    fun checkServer() {
        val url = _uiState.value.serverUrl
        if (url.isBlank()) {
            _uiState.update {
                it.copy(
                    serverStatus = "Colab URL kiritilmagan",
                    errorMessage = "Sozlamalar (⚙️) tugmasi orqali Google Colab URL manzilini kiriting"
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(serverStatus = "Tekshirilmoqda...", errorMessage = null) }
            api.checkHealth(url)
                .onSuccess { res ->
                    val engine = res.engine ?: "AI backend"
                    _uiState.update {
                        it.copy(
                            serverStatus = "Ulangan ($engine)",
                            statusMessage = "Colab server bilan aloqa o'rnatildi!"
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            serverStatus = "Ulanmadi",
                            errorMessage = err.message ?: "Server bilan aloqa o'rnatilmadi"
                        )
                    }
                }
        }
    }

    fun updatePitchShift(pitch: Int) {
        _uiState.update { it.copy(pitchShift = pitch.coerceIn(-12, 12)) }
    }

    fun updateVocalVolume(volume: Float) {
        _uiState.update { it.copy(vocalVolume = volume.coerceIn(0.2f, 1.8f)) }
    }

    fun setVoiceFromUri(uri: Uri) {
        viewModelScope.launch {
            val copied = copyUriToCache(uri, "voice_ref")
            if (copied != null) {
                _uiState.update {
                    it.copy(
                        voiceFile = copied.first,
                        voiceDisplayName = copied.second,
                        errorMessage = null,
                        statusMessage = "Ovoz namunasi tanlandi"
                    )
                }
            } else {
                _uiState.update { it.copy(errorMessage = "Ovoz faylini o'qib bo'lmadi") }
            }
        }
    }

    fun setSongFromUri(uri: Uri) {
        viewModelScope.launch {
            val copied = copyUriToCache(uri, "song_input")
            if (copied != null) {
                _uiState.update {
                    it.copy(
                        songFile = copied.first,
                        songDisplayName = copied.second,
                        errorMessage = null,
                        statusMessage = "Qo'shiq tanlandi"
                    )
                }
            } else {
                _uiState.update { it.copy(errorMessage = "Qo'shiq faylini o'qib bo'lmadi") }
            }
        }
    }

    fun toggleRecording() {
        if (_uiState.value.isRecording) {
            val recorded = recorder.stopRecording()
            _uiState.update {
                it.copy(
                    isRecording = false,
                    voiceFile = recorded ?: it.voiceFile,
                    voiceDisplayName = if (recorded != null) "Yozib olingan ovoz.m4a" else it.voiceDisplayName,
                    statusMessage = if (recorded != null) "Ovoz yozib olindi" else null,
                    errorMessage = if (recorded == null) "Yozuv juda qisqa bo'ldi" else null
                )
            }
        } else {
            runCatching {
                recorder.startRecording()
            }.onSuccess {
                _uiState.update {
                    it.copy(
                        isRecording = true,
                        statusMessage = "Ovoz yozilmoqda... 10-20 soniya gapiring/kuylang",
                        errorMessage = null
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(errorMessage = "Mikrofonni ishga tushirib bo'lmadi: ${err.message}")
                }
            }
        }
    }

    fun startCoverGeneration() {
        val state = _uiState.value
        if (state.serverUrl.isBlank()) {
            _uiState.update {
                it.copy(errorMessage = "Avval ⚙️ tugmasi orqali Google Colab URL manzilini kiriting")
            }
            return
        }
        val voice = state.voiceFile
        val song = state.songFile

        if (voice == null || song == null) {
            _uiState.update {
                it.copy(errorMessage = "Avval ovoz namunasini va qo'shiq faylini tanlang")
            }
            return
        }

        stopPlayback()
        pollJob?.cancel()
        _uiState.update {
            it.copy(
                isProcessing = true,
                progress = 5,
                stageText = "Fayllar Colab serveriga yuborilmoqda...",
                resultFile = null,
                errorMessage = null,
                statusMessage = null
            )
        }

        pollJob = viewModelScope.launch {
            val createResult = api.createCoverJob(
                baseUrl = state.serverUrl,
                voiceFile = voice,
                songFile = song,
                pitchShift = state.pitchShift,
                vocalVolume = state.vocalVolume
            )

            createResult.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isProcessing = false,
                        progress = 0,
                        stageText = "",
                        errorMessage = err.message ?: "Serverga yuborishda xatolik"
                    )
                }
                return@launch
            }

            val jobId = createResult.getOrThrow().job_id
            while (true) {
                delay(2500)
                val statusResult = api.getJobStatus(state.serverUrl, jobId)
                statusResult.onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isProcessing = false,
                            errorMessage = "Holatni tekshirishda xato: ${err.message}"
                        )
                    }
                    return@launch
                }

                val status = statusResult.getOrThrow()
                _uiState.update {
                    it.copy(
                        progress = status.progress.coerceIn(5, 99),
                        stageText = status.stage ?: "Qayta ishlanmoqda..."
                    )
                }

                when (status.status) {
                    "completed" -> {
                        val outFile = File(
                            getApplication<Application>().cacheDir,
                            "cover_${jobId}.wav"
                        )
                        api.downloadResult(state.serverUrl, jobId, outFile)
                            .onSuccess { downloaded ->
                                _uiState.update {
                                    it.copy(
                                        isProcessing = false,
                                        progress = 100,
                                        stageText = "Tayyor!",
                                        resultFile = downloaded,
                                        statusMessage = "AI Cover muvaffaqiyatli yaratildi!"
                                    )
                                }
                            }
                            .onFailure { err ->
                                _uiState.update {
                                    it.copy(
                                        isProcessing = false,
                                        errorMessage = "Natijani yuklab olib bo'lmadi: ${err.message}"
                                    )
                                }
                            }
                        return@launch
                    }

                    "failed" -> {
                        _uiState.update {
                            it.copy(
                                isProcessing = false,
                                progress = 0,
                                stageText = "",
                                errorMessage = status.error ?: "Serverda qayta ishlash xatosi"
                            )
                        }
                        return@launch
                    }
                }
            }
        }
    }

    fun togglePlayback() {
        val file = _uiState.value.resultFile ?: return
        if (_uiState.value.isPlayingResult) {
            stopPlayback()
        } else {
            player.play(file) {
                _uiState.update { it.copy(isPlayingResult = false) }
            }
            _uiState.update { it.copy(isPlayingResult = true) }
        }
    }

    private fun stopPlayback() {
        player.stop()
        _uiState.update { it.copy(isPlayingResult = false) }
    }

    fun saveResultToMusic() {
        val source = _uiState.value.resultFile ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            val fileName = "VoiceCover_${System.currentTimeMillis()}.wav"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/VoiceCover")
                }
            }

            runCatching {
                val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Fayl yaratib bo'lmadi")
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: error("O'tkazib bo'lmadi")
            }.onSuccess {
                _uiState.update { it.copy(statusMessage = "Music/VoiceCover papkasiga saqlandi") }
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = "Saqlashda xato: ${err.message}") }
            }
        }
    }

    private suspend fun copyUriToCache(uri: Uri, prefix: String): Pair<File, String>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = getApplication<Application>().contentResolver
                var displayName = "${prefix}.audio"
                resolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && nameIdx >= 0) {
                        displayName = cursor.getString(nameIdx) ?: displayName
                    }
                }
                val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val dest = File(getApplication<Application>().cacheDir, "${prefix}_${safeName}")
                resolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                } ?: return@runCatching null
                dest to displayName
            }.getOrNull()
        }

    override fun onCleared() {
        super.onCleared()
        pollJob?.cancel()
        recorder.release()
        player.stop()
    }
}
