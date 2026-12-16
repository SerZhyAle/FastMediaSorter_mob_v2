package com.sza.fastmediasorter.domain.cloud

import com.sza.fastmediasorter.data.cloud.CloudLocations
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType

/**
 * The path a file operation addresses this resource by: a cloud resource carries its account, so a copy
 * into it lands in that account even when another account holds a resource of the same path
 * (FMSAND-5674). Every other resource keeps its path.
 */
fun MediaResource.operationPath(): String =
    if (type == ResourceType.CLOUD) CloudLocations.withAccount(path, credentialsId) else path
