package com.uz.voicecover.data

data class CreateJobResponse(
    val job_id: String,
    val status: String,
    val message: String? = null
)

data class JobStatusResponse(
    val job_id: String,
    val status: String, // queued, processing, completed, failed
    val progress: Int = 0,
    val stage: String? = null,
    val error: String? = null,
    val result_url: String? = null
)

data class HealthResponse(
    val status: String,
    val engine: String? = null
)
