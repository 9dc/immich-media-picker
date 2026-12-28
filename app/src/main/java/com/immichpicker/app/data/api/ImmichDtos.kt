package com.immichpicker.app.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PingResponseDto(
    val res: String = ""
)

@Serializable
data class ServerAboutDto(
    val version: String = "",
    val build: String? = null
)

@Serializable
data class UserResponseDto(
    val id: String = "",
    val email: String = "",
    val name: String = ""
)

@Serializable
data class LoginRequestDto(
    val email: String,
    val password: String
)

@Serializable
data class LoginResponseDto(
    val accessToken: String = "",
    val userId: String = "",
    val userEmail: String = "",
    val name: String = ""
)

@Serializable
data class SearchMetadataRequestDto(
    val page: Int = 1,
    val size: Int = 250,
    val order: String = "desc",
    // No default on purpose: defaults are not serialized, and without this flag Immich omits the file size
    val withExif: Boolean,
    val isTrashed: Boolean = false,
    val isArchived: Boolean? = null,
    val isFavorite: Boolean? = null,
    val type: String? = null,
    val personIds: List<String>? = null,
    val albumIds: List<String>? = null,
    val originalFileName: String? = null,
    val city: String? = null,
    val country: String? = null,
    val make: String? = null,
    val model: String? = null,
    val description: String? = null,
    val ocr: String? = null
)

@Serializable
data class SearchSmartRequestDto(
    val query: String,
    val page: Int = 1,
    val size: Int = 150,
    // No default on purpose: defaults are not serialized, and without this flag Immich omits the file size
    val withExif: Boolean,
    val isTrashed: Boolean = false,
    val isFavorite: Boolean? = null,
    val type: String? = null,
    val personIds: List<String>? = null,
    val albumIds: List<String>? = null
)

@Serializable
data class SearchResponseDto(
    val assets: SearchAssetsPageDto = SearchAssetsPageDto()
)

@Serializable
data class SearchAssetsPageDto(
    val total: Int = 0,
    val count: Int = 0,
    val items: List<AssetResponseDto> = emptyList(),
    val nextPage: String? = null
)

@Serializable
data class AssetResponseDto(
    val id: String,
    val deviceAssetId: String? = null,
    val deviceId: String? = null,
    val type: String = "IMAGE",
    val originalFileName: String = "",
    val originalPath: String? = null,
    val originalMimeType: String? = null,
    val checksum: String? = null,
    val fileCreatedAt: String? = null,
    val fileModifiedAt: String? = null,
    val localDateTime: String? = null,
    val isFavorite: Boolean = false,
    val isArchived: Boolean = false,
    val isTrashed: Boolean = false,
    val isOffline: Boolean = false,
    val duration: String? = null,
    val duplicateId: String? = null,
    val exifInfo: ExifInfoDto? = null
)

@Serializable
data class ExifInfoDto(
    val fileSizeInByte: Long? = null,
    val exifImageWidth: Int? = null,
    val exifImageHeight: Int? = null,
    val make: String? = null,
    val model: String? = null,
    val city: String? = null,
    val state: String? = null,
    val country: String? = null,
    val description: String? = null,
    val dateTimeOriginal: String? = null
)

@Serializable
data class AlbumResponseDto(
    val id: String,
    val albumName: String = "",
    val description: String = "",
    val assetCount: Int = 0,
    val albumThumbnailAssetId: String? = null,
    val shared: Boolean = false,
    val updatedAt: String? = null,
    val createdAt: String? = null,
    val owner: AlbumOwnerDto? = null,
    val assets: List<AssetResponseDto> = emptyList()
)

@Serializable
data class AlbumOwnerDto(
    val id: String = "",
    val name: String = "",
    val email: String = ""
)

@Serializable
data class PeopleResponseDto(
    val total: Int = 0,
    val hidden: Int = 0,
    val hasNextPage: Boolean = false,
    val people: List<PersonResponseDto> = emptyList()
)

@Serializable
data class PersonResponseDto(
    val id: String,
    val name: String = "",
    val isHidden: Boolean = false,
    val isFavorite: Boolean = false,
    val thumbnailPath: String? = null,
    @SerialName("updatedAt") val updatedAt: String? = null
)
