package com.sza.fastmediasorter.core.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** The files of this list that exist now. The dispatcher is a parameter so that a test can substitute its own. */
suspend fun List<File>.filterOnDisk(dispatcher: CoroutineDispatcher = Dispatchers.IO): List<File> =
    if (isEmpty()) emptyList() else withContext(dispatcher) { filter { it.exists() } }

/** Deletes local [paths] and returns the ones that could not be deleted. */
suspend fun deleteFromDisk(
    paths: List<String>,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): List<String> =
    if (paths.isEmpty()) emptyList() else withContext(dispatcher) { paths.filterNot { File(it).delete() } }
