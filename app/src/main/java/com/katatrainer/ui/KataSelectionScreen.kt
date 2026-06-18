package com.katatrainer.ui

import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.katatrainer.data.KataReference
import com.katatrainer.data.KataReferenceManager
import com.katatrainer.data.ReferenceVideoProcessor
import kotlinx.coroutines.launch

/**
 * Screen for managing and selecting reference katas.
 *
 * Two modes:
 * - [Modes.TRAIN]: Pick a kata to practise against. Shows "Select" on each card.
 * - [Modes.MANAGE]: Add/delete reference katas.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KataSelectionScreen(
    mode: SelectionMode = SelectionMode.MANAGE,
    onKataSelected: (KataReference) -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { KataReferenceManager(context.filesDir) }
    val processor = remember { ReferenceVideoProcessor(context) }

    var katras by remember { mutableStateOf(manager.listKatas()) }
    var showAddDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<KataReference?>(null) }
    var processing by remember { mutableStateOf(false) }
    var processingProgress by remember { mutableFloatStateOf(0f) }
    var processingName by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val isTrainMode = mode == SelectionMode.TRAIN

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null && processingName.isNotEmpty()) {
            processing = true
            processingProgress = 0f
            scope.launch {
                try {
                    // First, copy the source video to internal storage so it's
                    // always available (SAF temporary permissions expire).
                    val kataName = processingName
                    manager.copyVideo(context, uri, kataName)

                    val kata = processor.processVideo(
                        videoUri = uri,
                        kataName = kataName,
                        onProgress = { p -> processingProgress = p }
                    )
                    if (kata != null) {
                        // Update videoContentUri to point to our local copy
                        val localUri = manager.getLocalVideoUriString(kataName)
                        val updatedKata = kata.copy(
                            recording = kata.recording.copy(videoContentUri = localUri)
                        )
                        manager.save(updatedKata)
                        katras = manager.listKatas()
                        showAddDialog = false
                    } else {
                        // No poses detected — remove the video copy we just made
                        manager.deleteVideo(kataName)
                        errorMessage =
                            "Could not detect poses in the video. Make sure your full body is visible throughout."
                    }
                } catch (e: Exception) {
                    Log.e("KataSelection", "Failed to process video", e)
                    errorMessage = "Error: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    processing = false
                    processingName = ""
                }
            }
        }
    }

    // ── Dialogs ──
    if (showAddDialog && !processing) {
        AddKataDialog(
            onPickVideo = { name ->
                processingName = name
                showAddDialog = false
                videoPicker.launch("video/*")
            },
            onDismiss = { showAddDialog = false }
        )
    }

    if (processing) {
        ProcessingOverlay(processingName, processingProgress)
    }

    // ── Rename dialog ──
    renameTarget?.let { target ->
        RenameDialog(
            currentName = target.name,
            onRename = { newName ->
                if (manager.rename(target.name, newName)) {
                    katras = manager.listKatas()
                }
                renameTarget = null
            },
            onDismiss = { renameTarget = null }
        )
    }

    // ── Screen ──
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (isTrainMode) "Select Reference Kata"
                        else "Manage Reference Katas"
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.Default.ArrowBack,
                            contentDescription = "Back",
                            tint = Color.White
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF1A1A1A),
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                )
            )
        },
        floatingActionButton = {
            if (!isTrainMode) {
                FloatingActionButton(
                    onClick = { showAddDialog = true },
                    containerColor = Color(0xFF4CAF50),
                    contentColor = Color.White
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Add Reference Kata")
                }
            }
        },
        containerColor = Color.Black
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (katras.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = if (isTrainMode)
                            "No reference katas available"
                        else
                            "No reference katas yet",
                        color = Color.Gray,
                        fontSize = 18.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = if (isTrainMode)
                            "Add a reference kata first by tapping Manage Katas from the menu."
                        else
                            "Tap + to import a video.\nThe app will extract pose data to use as a reference.",
                        color = Color(0xFF666666),
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                        lineHeight = 20.sp
                    )

                    if (isTrainMode) {
                        Spacer(modifier = Modifier.height(20.dp))
                        Button(
                            onClick = onBack,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF4CAF50)
                            )
                        ) {
                            Text("Back to Menu")
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(katras) { kata ->
                        KataReferenceCard(
                            kata = kata,
                            isTrainMode = isTrainMode,
                            onSelect = {
                                if (isTrainMode) onKataSelected(kata)
                            },
                            onPlay = {
                                val playUri = manager.getPlayUri(context, kata.name, kata.recording.videoContentUri)
                                if (playUri == null) {
                                    Toast.makeText(context, "No video file for this reference", Toast.LENGTH_SHORT).show()
                                    return@KataReferenceCard
                                }
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(playUri, "video/*")
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(intent)
                                } catch (e: Exception) {
                                    Log.e("KataSelection", "Failed to play reference video", e)
                                    val msg = if (playUri.scheme == "content")
                                        "Video file is no longer accessible. Re-import the reference."
                                    else
                                        "Could not play video: ${e.localizedMessage ?: "unknown error"}"
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onRename = { renameTarget = kata },
                            onDelete = {
                                manager.delete(kata.name)
                                katras = manager.listKatas()
                            }
                        )
                    }
                }
            }

            errorMessage?.let { msg ->
                Snackbar(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(16.dp),
                    action = {
                        TextButton(onClick = { errorMessage = null }) {
                            Text("OK", color = Color.White)
                        }
                    },
                    containerColor = Color(0xFFCF6679)
                ) {
                    Text(msg, color = Color.White)
                }
            }
        }
    }
}

enum class SelectionMode { TRAIN, MANAGE }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun KataReferenceCard(
    kata: KataReference,
    isTrainMode: Boolean,
    onSelect: () -> Unit,
    onPlay: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isTrainMode) Modifier.clickable(onClick = onSelect)
                else Modifier
            ),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .then(
                        if (!isTrainMode) Modifier.combinedClickable(
                            onClick = {},
                            onLongClick = onRename
                        ) else Modifier
                    )
            ) {
                Text(
                    text = kata.name,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${kata.frameCount} frames • ${kata.durationMs / 1000}s",
                    color = Color(0xFF888888),
                    fontSize = 13.sp
                )
            }

            if (isTrainMode) {
                IconButton(onClick = onSelect) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = "Select for training",
                        tint = Color(0xFF4CAF50),
                        modifier = Modifier.size(32.dp)
                    )
                }
            } else {
                // Play reference video
                IconButton(onClick = onPlay) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = "Play reference video",
                        tint = Color(0xFF4CAF50)
                    )
                }
                // Delete
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete",
                        tint = Color(0xFFCF6679)
                    )
                }
            }
        }
    }
}

@Composable
private fun AddKataDialog(
    onPickVideo: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF2A2A2A),
        title = { Text("Add Reference Kata", color = Color.White) },
        text = {
            Column {
                Text(
                    "Name this kata, then pick a video file.",
                    color = Color(0xFFAAAAAA),
                    fontSize = 14.sp
                )
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Kata name", color = Color(0xFF888888)) },
                    placeholder = { Text("e.g. Heian Shodan", color = Color(0xFF555555)) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF4CAF50),
                        unfocusedBorderColor = Color(0xFF555555),
                        cursorColor = Color(0xFF4CAF50)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onPickVideo(name.trim().ifEmpty { "Kata" })
                }
            ) {
                Text("Pick Video", color = Color(0xFF4CAF50))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Color(0xFF888888))
            }
        }
    )
}

@Composable
private fun RenameDialog(
    currentName: String,
    onRename: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(currentName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF2A2A2A),
        title = { Text("Rename Kata", color = Color.White) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("New name", color = Color(0xFF888888)) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = Color(0xFF4CAF50),
                    unfocusedBorderColor = Color(0xFF555555),
                    cursorColor = Color(0xFF4CAF50)
                ),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onRename(name.trim()) }
            ) {
                Text("Rename", color = Color(0xFF4CAF50))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Color(0xFF888888))
            }
        }
    )
}

@Composable
private fun ProcessingOverlay(kataName: String, progress: Float) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xCC000000)),
        contentAlignment = Alignment.Center
    ) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2A2A))
        ) {
            Column(
                modifier = Modifier.padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(
                    progress = { progress },
                    color = Color(0xFF4CAF50),
                    trackColor = Color(0xFF333333),
                    strokeWidth = 4.dp,
                    modifier = Modifier.size(64.dp)
                )
                Spacer(modifier = Modifier.height(20.dp))
                Text(
                    text = "Processing \"$kataName\"",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Extracting poses from video…",
                    color = Color(0xFF888888),
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${(progress * 100).toInt()}%",
                    color = Color(0xFF4CAF50),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
