package com.example.data.model

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class SearchResponseDto(
    @param:Json(name = "success") val success: Boolean = false,
    @param:Json(name = "data") val data: SearchDataDto? = null
)

@JsonClass(generateAdapter = true)
data class SearchDataDto(
    @param:Json(name = "total") val total: Int? = null,
    @param:Json(name = "results") val results: List<SongItemDto>? = null
)

@JsonClass(generateAdapter = true)
data class PlaylistsResponseDto(
    @param:Json(name = "success") val success: Boolean = false,
    @param:Json(name = "data") val data: PlaylistDataDto? = null
)

@JsonClass(generateAdapter = true)
data class PlaylistDataDto(
    @param:Json(name = "total") val total: Int? = null,
    @param:Json(name = "results") val results: List<PlaylistItemDto>? = null
)

@JsonClass(generateAdapter = true)
data class PlaylistDetailResponseDto(
    @param:Json(name = "success") val success: Boolean = false,
    @param:Json(name = "data") val data: PlaylistDetailDataDto? = null
)

@JsonClass(generateAdapter = true)
data class PlaylistDetailDataDto(
    @param:Json(name = "id") val id: String? = null,
    @param:Json(name = "name") val name: String? = null,
    @param:Json(name = "title") val title: String? = null,
    @param:Json(name = "description") val description: String? = null,
    @param:Json(name = "subtitle") val subtitle: String? = null,
    @param:Json(name = "image") val image: Any? = null,
    @param:Json(name = "songCount") val songCount: Any? = null,
    @param:Json(name = "songs") val songs: List<SongItemDto>? = null
)

@JsonClass(generateAdapter = true)
data class PlaylistItemDto(
    @param:Json(name = "id") val id: String? = null,
    @param:Json(name = "name") val name: String? = null,
    @param:Json(name = "title") val title: String? = null,
    @param:Json(name = "subtitle") val subtitle: String? = null,
    @param:Json(name = "description") val description: String? = null,
    @param:Json(name = "image") val image: Any? = null,
    @param:Json(name = "songCount") val songCount: Any? = null
)

@JsonClass(generateAdapter = true)
data class SongItemDto(
    @param:Json(name = "id") val id: String? = null,
    @param:Json(name = "name") val name: String? = null,
    @param:Json(name = "duration") val duration: Any? = null,
    @param:Json(name = "year") val year: String? = null,
    @param:Json(name = "album") val album: Any? = null,
    @param:Json(name = "artists") val artists: Any? = null,
    @param:Json(name = "image") val image: Any? = null,
    @param:Json(name = "downloadUrl") val downloadUrl: Any? = null,
    @param:Json(name = "language") val language: String? = null
)
