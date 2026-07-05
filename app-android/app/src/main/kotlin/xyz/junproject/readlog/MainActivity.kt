package xyz.junproject.readlog

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import xyz.junproject.readlog.ui.ReadlogApp

/**
 * 단일 Activity — Compose NavHost([ReadlogApp])로 목록·목차·챕터·설정 4화면을 호스트한다(p04).
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                ReadlogApp()
            }
        }
    }
}
