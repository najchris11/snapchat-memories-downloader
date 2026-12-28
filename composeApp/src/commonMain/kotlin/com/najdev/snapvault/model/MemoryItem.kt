package com.najdev.snapvault.model

data class MemoryItem(
    val id: String,
    val url: String,
    val isGet: Boolean,
    val dateStr: String?,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val downloadedPath: String? = null,
    val isDownloaded: Boolean = false,
)
