package com.sza.fastmediasorter.domain.model

/**
 * Domain-layer aliases for device profile models whose canonical definitions stay in `data.model`
 * to keep R8/ProGuard enum keep rules unchanged while letting UI callers depend on `domain.model`.
 */
typealias DeviceProfile = com.sza.fastmediasorter.data.model.DeviceProfile
typealias DeviceProfileType = com.sza.fastmediasorter.data.model.DeviceProfileType
