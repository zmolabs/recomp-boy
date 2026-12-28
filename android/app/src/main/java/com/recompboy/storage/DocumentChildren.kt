package com.recompboy.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

internal fun ContentResolver.documentChildren(tree: Uri, id: String, cancel: CancellationSignal? = null): List<RomDocument> {
    val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    return checkNotNull(query(uri, columns, null, null, null, cancel)).use { cursor ->
        check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
        check(cursor.extras.getString(DocumentsContract.EXTRA_ERROR) == null)
        buildList {
            while (cursor.moveToNext()) {
                cancel?.throwIfCanceled()
                val childId = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                add(RomDocument(childId, name, cursor.getString(2) == Document.MIME_TYPE_DIR))
            }
        }
    }
}
