package com.uz.voicecover.data

import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class CoverApiClient {
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private fun normalizeBaseUrl(raw: String): String =
        raw.trim().trimEnd('/')

    suspend fun checkHealth(baseUrl: String): Result<HealthResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${normalizeBaseUrl(baseUrl)}/health"
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("Server xatosi: ${response.code}")
                }
                gson.fromJson(body, HealthResponse::class.java)
            }
        }
    }

    suspend fun createCoverJob(
        baseUrl: String,
        voiceFile: File,
        songFile: File,
        pitchShift: Int,
        vocalVolume: Float
    ): Result<CreateJobResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val audioMediaType = "audio/*".toMediaType()
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "voice",
                    voiceFile.name,
                    voiceFile.asRequestBody(audioMediaType)
                )
                .addFormDataPart(
                    "song",
                    songFile.name,
                    songFile.asRequestBody(audioMediaType)
                )
                .addFormDataPart("pitch_shift", pitchShift.toString())
                .addFormDataPart("vocal_volume", vocalVolume.toString())
                .build()

            val request = Request.Builder()
                .url("${normalizeBaseUrl(baseUrl)}/api/jobs")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("Yuklashda xato (${response.code}): $text")
                }
                gson.fromJson(text, CreateJobResponse::class.java)
            }
        }
    }

    suspend fun getJobStatus(baseUrl: String, jobId: String): Result<JobStatusResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url("${normalizeBaseUrl(baseUrl)}/api/jobs/$jobId")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw IOException("Holatni olishda xato: ${response.code}")
                    }
                    gson.fromJson(text, JobStatusResponse::class.java)
                }
            }
        }

    suspend fun downloadResult(baseUrl: String, jobId: String, targetFile: File): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url("${normalizeBaseUrl(baseUrl)}/api/jobs/$jobId/result")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Natijani yuklab olishda xato: ${response.code}")
                    }
                    val input = response.body?.byteStream()
                        ?: throw IOException("Bo'sh javob qaytdi")
                    targetFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                    targetFile
                }
            }
        }
}
