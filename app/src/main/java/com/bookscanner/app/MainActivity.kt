package com.bookscanner.app

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.bookscanner.app.store.Project
import com.bookscanner.app.store.ProjectStore
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private lateinit var store: ProjectStore
    private lateinit var nameInput: TextInputEditText
    private lateinit var fileNamePreview: TextView
    private lateinit var projectList: ListView
    private lateinit var emptyText: TextView
    private var projects: List<Project> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = ProjectStore(this)

        nameInput = findViewById(R.id.nameInput)
        fileNamePreview = findViewById(R.id.fileNamePreview)
        projectList = findViewById(R.id.projectList)
        emptyText = findViewById(R.id.emptyText)

        val base = (20 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(base + bars.left, base + bars.top, base + bars.right, base + max(bars.bottom, ime.bottom))
            insets
        }

        nameInput.doAfterTextChanged { updateFileNamePreview() }
        nameInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                startNew()
                true
            } else {
                false
            }
        }
        updateFileNamePreview()

        findViewById<MaterialButton>(R.id.startButton).setOnClickListener { startNew() }
        projectList.setOnItemClickListener { _, _, position, _ ->
            projects.getOrNull(position)?.let { showProjectOptions(it) }
        }
    }

    override fun onResume() {
        super.onResume()
        reloadList()
    }

    private fun updateFileNamePreview() {
        val name = nameInput.text?.toString().orEmpty().trim()
        fileNamePreview.text = if (name.isEmpty()) {
            "The file is saved in Downloads/BookScanner"
        } else {
            "Saved as Downloads/BookScanner/" + ProjectStore.fileNameFor(name, System.currentTimeMillis())
        }
    }

    private fun startNew() {
        val name = nameInput.text?.toString().orEmpty().trim()
        if (name.isEmpty()) {
            nameInput.error = "Enter the book name first"
            return
        }
        lifecycleScope.launch {
            val p = withContext(Dispatchers.IO) { store.create(name) }
            nameInput.setText("")
            openScanner(p)
        }
    }

    private fun openScanner(p: Project) {
        startActivity(Intent(this, ScanActivity::class.java).putExtra(ScanActivity.EXTRA_PROJECT_ID, p.id))
    }

    private fun reloadList() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { store.list() }
            projects = list
            val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            val labels = list.map { p ->
                "${p.name}\n${p.pages.size} pages · ${df.format(Date(p.updatedAt))}"
            }
            projectList.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1, labels)
            emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showProjectOptions(p: Project) {
        val options = arrayOf("Continue scanning", "Open in Word", "Share", "Delete")
        MaterialAlertDialogBuilder(this)
            .setTitle(p.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> openScanner(p)
                    1 -> withDocx(p) { DocActions.open(this, store, p) }
                    2 -> withDocx(p) { DocActions.share(this, store, p) }
                    3 -> confirmDelete(p)
                    else -> {}
                }
            }
            .show()
    }

    /** Rebuilds the .docx from the stored scans, then runs [action]. */
    private fun withDocx(p: Project, action: () -> Unit) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                // always rebuild, so books scanned with an older version get the newest cleanup
                store.exportDocx(p)
                Unit
            }
            action()
        }
    }

    private fun confirmDelete(p: Project) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete \"${p.name}\"?")
            .setMessage("This removes the scanned pages and the .docx in Downloads/BookScanner.")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { store.delete(p) }
                    reloadList()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
