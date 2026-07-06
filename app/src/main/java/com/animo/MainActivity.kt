package com.animo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.animo.data.model.Project
import com.animo.ui.browser.BrowserScreen
import com.animo.ui.editor.EditorPlaceholder
import com.animo.ui.theme.AnimoTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AnimoTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // Deliberately simple two-screen navigation — no navigation
                    // library (each dependency is a CI-failure surface).
                    var openProject by remember { mutableStateOf<Project?>(null) }

                    val current = openProject
                    if (current == null) {
                        BrowserScreen(onOpenProject = { openProject = it })
                    } else {
                        EditorPlaceholder(project = current, onBack = { openProject = null })
                    }
                }
            }
        }
    }
}
