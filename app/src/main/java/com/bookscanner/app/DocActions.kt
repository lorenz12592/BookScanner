package com.bookscanner.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import com.bookscanner.app.doc.DocxWriter
import com.bookscanner.app.store.Project
import com.bookscanner.app.store.ProjectStore

/** Open the .docx in Word (or any app that reads .docx) or share it. */
object DocActions {

    fun open(activity: Activity, store: ProjectStore, p: Project) {
        val uri = store.openUri(p)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, DocxWriter.MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(intent)
        } catch (e: SecurityException) {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(store.shareUri(p), DocxWriter.MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                activity,
                "No app can open .docx yet. Install Microsoft Word from the Play Store.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    fun share(activity: Activity, store: ProjectStore, p: Project) {
        val uri = store.openUri(p)
        val send = Intent(Intent.ACTION_SEND)
            .setType(DocxWriter.MIME)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, p.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(p.fileName, uri)
        activity.startActivity(Intent.createChooser(send, "Share ${p.fileName}"))
    }
}
