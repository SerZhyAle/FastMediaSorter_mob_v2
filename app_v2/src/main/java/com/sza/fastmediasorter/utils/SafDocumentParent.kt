package com.sza.fastmediasorter.utils

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import timber.log.Timber
import java.io.FileNotFoundException

/**
 * The folder document that holds a tree-based document. A document URI does not carry its parent,
 * and cutting the URI string yields `.../document`, which is no document at all, so the provider is
 * asked. Works only while the document exists: a moved or deleted document has no path to report.
 */
internal object SafDocumentParent {

    private const val TREE_SEGMENT = "tree"

    fun of(context: Context, document: Uri): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isTreeBased(document)) return null
        val path = try {
            DocumentsContract.findDocumentPath(context.contentResolver, document)?.path
        } catch (e: FileNotFoundException) {
            Timber.w("fdsec: the document's folder is unknown to its provider (%s)", e.javaClass.simpleName)
            null
        } catch (e: UnsupportedOperationException) {
            Timber.w("fdsec: the provider cannot name a document's folder (%s)", e.javaClass.simpleName)
            null
        } catch (e: SecurityException) {
            Timber.w("fdsec: the provider refused to name a document's folder (%s)", e.javaClass.simpleName)
            null
        } catch (e: IllegalArgumentException) {
            Timber.w("fdsec: the provider did not accept the document address (%s)", e.javaClass.simpleName)
            null
        }
        // The path runs from the tree root to the document itself, so its parent is the entry before last.
        return path?.takeIf { it.size >= 2 }?.let { ids ->
            DocumentsContract.buildDocumentUriUsingTree(document, ids[ids.size - 2])
        }
    }

    // DocumentsContract.isTreeUri is API 24 and the legacy flavor starts at 23.
    fun isTreeBased(uri: Uri): Boolean = uri.pathSegments.firstOrNull() == TREE_SEGMENT
}
