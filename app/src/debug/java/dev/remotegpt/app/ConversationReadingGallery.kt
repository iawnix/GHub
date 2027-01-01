package dev.remotegpt.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Synthetic, offline reading sample. No service, host profile or ViewModel. */
@Composable internal fun ConversationReadingGallery() {
    val rows by produceState(emptyList<ConversationRow>()) {
        value = withContext(Dispatchers.Default) {
            val reply = TimelineItem("answer", "demo", "agentMessage",
                "### 验证结果\n\n训练脚本 src/train.py 已更新，改动 +2 −1。\n\n" +
                    "对每帧计算误差 \\(e_i = y_i - \\hat{y}_i\\)，再取均方根。\n\n" +
                    "\\[ \\mathrm{RMSE} = \\sqrt{\\frac{1}{n}\\sum_{i=1}^{n} e_i^2} \\]\n\n" +
                    "本轮 23 帧均通过检查。运行 **验证集** 可复查误差分布。", true)
            val timeline = buildList {
                add(TimelineItem("prompt", "demo", "userMessage", "检查采样帧，更新训练配置并验证。", true))
                repeat(23) { add(TimelineItem("image$it", "demo", "imageView", "", true, listOf("/sample/frame-$it.png"))) }
                repeat(8) {
                    add(TimelineItem("run$it", "demo", "commandExecution", "\u001b[32m[PASS]\u001b[0m validation", true,
                        executionStatus = "completed",
                        commandExecution = CommandExecutionDetails("python train.py --eval --batch $it", "/sample", 0, 2400)))
                }
                add(TimelineItem("patch", "demo", "fileChange", "", true, executionStatus = "completed",
                    fileEdits = listOf(FileEdit("src/train.py",
                        "@@ -24,2 +24,3 @@\n-batch_size = 16\n+batch_size = 32\n+use_amp = True\n seed = 42", "update"))))
                add(reply)
            }
            val result = ChatMarkdownParser().parse(reply.text)
            val blocks = (result.node as ChatMarkdownRoot).blocks.map { PreparsedMarkdownBlock(it, result.referenceLinkHandler) }
            buildConversationRowsWithAst(timeline.groupBy { it.turnId }.entries.toList(),
                mapOf(reply.identityKey to blocks), null, "demo", "completed")
        }
    }
    val selection = remember { ChatSelection() }
    val list = rememberLazyListState()
    val padding = PaddingValues(16.dp)
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding()) {
            LazyColumn(Modifier.align(Alignment.TopCenter).widthIn(max = 760.dp).fillMaxSize().chatSelectionInput(selection) {},
                state = list, contentPadding = padding,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(rows, key = { it.key }, contentType = { it.contentType }) { row ->
                    ConversationRowContent(row, {}, "completed", false, true,
                        emptyMap(), emptySet(), {}, null, selection = selection)
                }
            }
            SelectionOverlay(selection, list, padding)
        }
    }
}
