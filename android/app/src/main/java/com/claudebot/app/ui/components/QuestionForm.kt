package com.claudebot.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.claudebot.app.ui.QuestionForm
import com.claudebot.app.ui.theme.*

/** Every part of one request, answered together. Choices can change until Submit. */
@Composable
fun QuestionFormCard(
    form: QuestionForm,
    answers: List<String>,
    submitting: Boolean,
    error: String?,
    onAnswer: (part: Int, answer: String) -> Unit,
    onSubmit: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            form.parts.forEachIndexed { index, part ->
                val answer = answers.getOrElse(index) { "" }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${index + 1}. " + part.header.ifEmpty { "Question" },
                        color = AccentOrangeLight, fontSize = 12.sp,
                    )
                    Text(part.question, color = BotText, fontSize = 13.sp)
                    part.options.forEach { option ->
                        val picked = option.label == answer
                        OutlinedButton(
                            onClick = { onAnswer(index, option.label) },
                            enabled = !submitting,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, if (picked) ConnectedGreen else AccentOrange),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = if (picked) ConnectedGreen else AccentOrange,
                            ),
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Text((if (picked) "\u2713 " else "") + option.label, fontSize = 14.sp)
                                if (option.description.isNotEmpty()) {
                                    Text(option.description, fontSize = 11.sp, color = SessionLabel)
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = if (part.options.any { it.label == answer }) "" else answer,
                        onValueChange = { onAnswer(index, it) },
                        enabled = !submitting,
                        placeholder = {
                            Text(if (part.options.isEmpty()) "Type your answer" else "Or type your own", fontSize = 13.sp)
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = BotText, unfocusedTextColor = BotText,
                        ),
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        if (error != null) Text(error, color = DisconnectedRed, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        val left = form.parts.indices.count { answers.getOrElse(it) { "" }.isBlank() }
        Button(
            onClick = onSubmit,
            enabled = left == 0 && !submitting,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = ConnectedGreen, contentColor = Color.White),
        ) {
            Text(if (submitting) "Sending\u2026" else if (left > 0) "$left left to answer" else "Submit")
        }
    }
}
