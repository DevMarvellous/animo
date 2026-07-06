package com.animo.ui.browser

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class BrowserViewModel(app: Application) : AndroidViewModel(app) {

    private val store = ProjectStore(File(app.filesDir, "projects"))

    private val _projects = MutableStateFlow<List<Project>>(emptyList())
    val projects: StateFlow<List<Project>> = _projects

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _projects.value = store.list().sortedByDescending { it.modifiedAt }
        }
    }

    fun create(name: String, width: Int, height: Int, fps: Int, onCreated: (Project) -> Unit) {
        viewModelScope.launch {
            val project = store.create(name.ifBlank { "Untitled" }, width, height, fps)
            refresh()
            onCreated(project)
        }
    }

    fun rename(id: String, newName: String) {
        viewModelScope.launch {
            store.rename(id, newName.ifBlank { "Untitled" })
            refresh()
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            store.delete(id)
            refresh()
        }
    }
}
