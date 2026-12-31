package com.sza.fastmediasorter.data.local.db

import com.sza.streams.catalog.StreamChannelIdentity

/**
 * S1851: the identity of a catalog row. Prefers the key its write path already derived
 * (StreamSourceRepository.withIdentity) and derives one only when that column is still empty - it
 * defaults to "" and a row that never went through a write path would otherwise match nothing.
 */
fun StreamSourceEntity.streamIdentity(): String = StreamChannelIdentity.ofOrDefault(identityKey, url)
