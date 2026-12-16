package com.sza.fastmediasorter.domain.model

import com.google.gson.annotations.SerializedName

/**
 * FMSAND-5615: serializable folder auto-sorting rule referencing resources by path+type and exchange id.
 * Every wire name is pinned: this model sits outside the `domain.usecase.Backup**` keep rule.
 */
data class BackupAutoSortRule(
    @SerializedName("name")
    val name: String = "",
    @SerializedName("sourceResourcePath")
    val sourceResourcePath: String = "",
    @SerializedName("sourceResourceType")
    val sourceResourceType: String = "LOCAL",
    @SerializedName("sourceExchangeAccount")
    val sourceExchangeAccount: String? = null,
    @SerializedName("sourceExchangeResourceId")
    val sourceExchangeResourceId: String? = null,
    @SerializedName("priorityOrder")
    val priorityOrder: Int = 0,
    @SerializedName("isEnabled")
    val isEnabled: Boolean = true,
    @SerializedName("mediaTypesMask")
    val mediaTypesMask: Int = 0,
    @SerializedName("namePattern")
    val namePattern: String? = null,
    @SerializedName("nameMatchMode")
    val nameMatchMode: String = "CONTAINS",
    @SerializedName("minSizeBytes")
    val minSizeBytes: Long? = null,
    @SerializedName("maxSizeBytes")
    val maxSizeBytes: Long? = null,
    @SerializedName("minAgeDays")
    val minAgeDays: Int? = null,
    @SerializedName("maxAgeDays")
    val maxAgeDays: Int? = null,
    @SerializedName("action")
    val action: String = "MOVE",
    @SerializedName("targetResourcePath")
    val targetResourcePath: String = "",
    @SerializedName("targetResourceType")
    val targetResourceType: String = "LOCAL",
    @SerializedName("targetExchangeAccount")
    val targetExchangeAccount: String? = null,
    @SerializedName("targetExchangeResourceId")
    val targetExchangeResourceId: String? = null,
    @SerializedName("targetSubfolder")
    val targetSubfolder: String? = null,
    @SerializedName("subfolderMode")
    val subfolderMode: String = "NONE",
    @SerializedName("createdAt")
    val createdAt: Long = 0L,
    @SerializedName("updatedAt")
    val updatedAt: Long = 0L,
)
