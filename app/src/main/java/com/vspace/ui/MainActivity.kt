package com.vspace.ui

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.vspace.core.GuestInstaller
import com.vspace.core.VirtualCore
import com.vspace.vams.VAMS

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Screen() } }
    }

    @Composable
    fun Screen() {
        var items by remember { mutableStateOf(VirtualCore.registry.all()) }
        var msg by remember { mutableStateOf("") }
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri ?: return@rememberLauncherForActivityResult
            try {
                val (pkg, apk) = GuestInstaller.install(this, uri)
                VirtualCore.registry.create(pkg, apk)
                VAMS.register(VAMS.Guest(pkg, apk, VirtualCore.registry.all().last { it.pkg == pkg }.userId))
                items = VirtualCore.registry.all()
            } catch (t: Throwable) { msg = t.message ?: t.toString() }
        }
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { pick.launch(arrayOf("application/vnd.android.package-archive", "*/*")) }) {
                Text("ThÃªm instance tá»« APK")
            }
            Text("Automation token: ${com.vspace.automation.AutomationReceiver.token(this@MainActivity)}")
            if (msg.isNotEmpty()) Text(msg, color = MaterialTheme.colorScheme.error)
            items.forEach { i ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${i.pkg}  user ${i.userId}  (p${i.slot})\n${i.manufacturer} ${i.model}")
                    Button(onClick = {
                        try { VAMS.launch(i.pkg, i.userId, i.slot) } catch (t: Throwable) { msg = t.toString() }
                    }) { Text("Má»Ÿ") }
                }
            }
        }
    }
}

