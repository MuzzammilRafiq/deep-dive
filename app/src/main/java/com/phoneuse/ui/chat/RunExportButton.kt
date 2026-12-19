package com.phoneuse.ui.chat

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.phoneuse.log.logTaps
import com.phoneuse.chat.*
import com.phoneuse.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RunExportButton(messages: List<ChatMessage>, reply: ChatMessage) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember(reply.id) { mutableStateOf(false) }
    var include by remember(reply.id) { mutableStateOf(false) }
    var pending by remember(reply.id) { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val report = pending
        pending = null
        if (uri != null && report != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(report) } }.isSuccess
            }
            Toast.makeText(context, if (ok) tr("Saved", "저장됨") else tr("Couldn’t save", "저장하지 못했어요"), Toast.LENGTH_SHORT).show()
            if (ok) { open = false; include = false }
        }
    }
    TextButton(onClick = { include = false; open = true }) { Text(tr("Export this run", "이 작업만 내보내기")) }
    if (!open) return
    val preview = remember(messages, reply, include) { runReport(messages, reply, include) }
    AlertDialog(
        modifier = Modifier.logTaps("dialog"),
        onDismissRequest = { open = false; include = false },
        title = { Text(tr("Review before saving", "저장할 내용 확인")) },
        text = {
            Column {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(include, { include = it })
                    Text(tr("Include private text, results, queries and links", "개인 입력·결과·검색어·링크 포함"))
                }
                Text(preview, Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()))
            }
        },
        confirmButton = {
            TextButton(onClick = { pending = preview; save.launch("OpenPhoneUse-${reply.id}.txt") }) { Text(tr("Save", "저장")) }
        },
        dismissButton = { TextButton(onClick = { open = false; include = false }) { Text(tr("Cancel", "취소")) } },
    )
}
