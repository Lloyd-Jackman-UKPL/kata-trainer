package com.katatrainer

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import com.katatrainer.data.KataReference
import com.katatrainer.ui.*

/**
 * Navigation routes for the app.
 */
sealed class Screen {
    object MainMenu : Screen()
    object Camera : Screen()
    data class Review(val fileName: String) : Screen()
    object ManageKatas : Screen()
    object SelectKataForTraining : Screen()
    object RecordingsList : Screen()
    data class TrainAgainstKata(val reference: KataReference) : Screen()
    data class TrainingReview(val fileName: String) : Screen()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    surface = Color.Black,
                    background = Color.Black
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AppNavigation()
                }
            }
        }
    }
}

@Composable
private fun AppNavigation() {
    var screen by remember { mutableStateOf<Screen>(Screen.MainMenu) }
    val context = LocalContext.current
    val backPressTime = remember { mutableLongStateOf(0L) }

    // Intercept system back (triangle) button
    BackHandler(enabled = true) {
        when (screen) {
            is Screen.MainMenu -> {
                // Double-tap to exit
                val now = System.currentTimeMillis()
                if (now - backPressTime.longValue > 2000L) {
                    backPressTime.longValue = now
                    Toast.makeText(context, "Press back again to exit", Toast.LENGTH_SHORT).show()
                } else {
                    (context as? ComponentActivity)?.finish()
                }
            }
            else -> {
                // Navigate back to main menu
                screen = Screen.MainMenu
            }
        }
    }

    when (val s = screen) {
        Screen.MainMenu -> {
            MainMenuScreen(
                onRecord = { screen = Screen.Camera },
                onTrain = { screen = Screen.SelectKataForTraining },
                onManageKatas = { screen = Screen.ManageKatas },
                onReviewRecordings = { screen = Screen.RecordingsList }
            )
        }

        Screen.Camera -> {
            KataTrainerScreen(
                onReviewRecording = { fileName ->
                    screen = Screen.Review(fileName)
                }
            )
        }

        is Screen.Review -> {
            ReviewScreen(
                fileName = s.fileName,
                onBack = { screen = Screen.MainMenu }
            )
        }

        Screen.ManageKatas -> {
            KataSelectionScreen(
                mode = SelectionMode.MANAGE,
                onBack = { screen = Screen.MainMenu }
            )
        }

        Screen.SelectKataForTraining -> {
            KataSelectionScreen(
                mode = SelectionMode.TRAIN,
                onKataSelected = { kata ->
                    screen = Screen.TrainAgainstKata(kata)
                },
                onBack = { screen = Screen.MainMenu }
            )
        }

        is Screen.TrainAgainstKata -> {
            TrainingScreen(
                reference = s.reference,
                onBack = { screen = Screen.MainMenu },
                onReviewTraining = { fileName ->
                    screen = Screen.TrainingReview(fileName)
                }
            )
        }

        is Screen.TrainingReview -> {
            TrainingReviewScreen(
                fileName = s.fileName,
                onBack = { screen = Screen.MainMenu }
            )
        }

        Screen.RecordingsList -> {
            RecordingsListScreen(
                onPlayRecording = { fileName ->
                    screen = Screen.Review(fileName)
                },
                onBack = { screen = Screen.MainMenu }
            )
        }
    }
}
