package com.rparves.moneymanager.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rparves.moneymanager.ui.theme.LocalExtra
import java.math.BigDecimal

/**
 * Built-in calculator shown as a bottom sheet over the Add/Edit screen,
 * so a total can be worked out (e.g. 120 × 3 + 45) without leaving the app.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalculatorSheet(
    initial: String,
    cur: String,
    accent: Color,
    onUse: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ex = LocalExtra.current
    val haptic = LocalHapticFeedback.current
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var expr by rememberSaveable {
        mutableStateOf(initial.replace(",", "").trim().takeIf { s -> s.toBigDecimalOrNull()?.let { it.signum() > 0 } == true } ?: "")
    }
    var hint by rememberSaveable { mutableStateOf<String?>(null) }

    val res = CalcEngine.evaluate(expr)
    val value: BigDecimal? = res?.value
    val hasOp = expr.any { CalcEngine.isOp(it) || it == CalcEngine.PERCENT }

    fun press(k: String) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        hint = null
        if (k == "=") {
            val r = CalcEngine.evaluate(expr)
            when {
                r == null -> {}
                r.error != null -> hint = r.error
                r.value != null && r.value.signum() < 0 -> hint = "Result is below zero"
                r.value != null -> expr = CalcEngine.toAmount(r.value)
            }
        } else {
            expr = CalcEngine.press(expr, k)
        }
    }

    fun use() {
        val v = value
        when {
            res?.error != null -> hint = res.error
            v == null || v.signum() <= 0 -> hint = "Work out an amount greater than zero"
            v >= BigDecimal("1000000000") -> hint = "That amount is too large"
            else -> onUse(CalcEngine.toAmount(v))
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, containerColor = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Calculator", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)

            // Display
            Panel {
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 104.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        if (expr.isEmpty()) "0" else CalcEngine.prettyExpr(expr),
                        fontSize = if (expr.length > 18) 22.sp else 30.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (expr.isEmpty()) ex.muted else MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Expression ${expr.ifEmpty { "0" }}" },
                    )
                    val preview = when {
                        hint != null -> hint!!
                        res?.error != null -> res.error ?: ""
                        hasOp && value != null -> "= " + cur + CalcEngine.pretty(value)
                        else -> ""
                    }
                    Text(
                        preview,
                        fontSize = 16.sp, fontWeight = FontWeight.Medium,
                        color = if (hint != null || res?.error != null) ex.expense else ex.muted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }

            // Keypad
            val rows = listOf(
                listOf("C", "⌫", "%", "÷"),
                listOf("7", "8", "9", "×"),
                listOf("4", "5", "6", "−"),
                listOf("1", "2", "3", "+"),
                listOf("00", "0", ".", "="),
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows.forEach { r ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        r.forEach { k -> CalcKey(k, accent) { press(k) } }
                    }
                }
            }

            Button(
                onClick = { use() },
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = ex.onAccent),
            ) {
                val label = if (value != null && value.signum() > 0) "Use " + cur + CalcEngine.pretty(value.setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros()) else "Use amount"
                Text(label, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun RowScope.CalcKey(k: String, accent: Color, onClick: () -> Unit) {
    val ex = LocalExtra.current
    val isOp = k.length == 1 && (CalcEngine.isOp(k[0]) || k == "%")
    val isEq = k == "="
    val isFn = k == "C" || k == "⌫"
    val bg = when {
        isEq -> accent
        isOp -> accent.copy(alpha = 0.16f)
        else -> MaterialTheme.colorScheme.surface
    }
    val fg = when {
        isEq -> ex.onAccent
        isOp -> accent
        isFn -> ex.expense
        else -> MaterialTheme.colorScheme.onSurface
    }
    val desc = when (k) {
        "C" -> "Clear"; "⌫" -> "Delete"; "%" -> "Percent"; "÷" -> "Divide"; "×" -> "Multiply"
        "−" -> "Minus"; "+" -> "Plus"; "=" -> "Equals"; "." -> "Decimal point"; else -> k
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = bg,
        border = if (isEq || isOp) null else BorderStroke(1.dp, ex.border),
        modifier = Modifier.weight(1f).height(56.dp).semantics { contentDescription = desc },
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (k == "⌫") Icon(Icons.AutoMirrored.Outlined.Backspace, contentDescription = null, tint = fg, modifier = Modifier.size(22.dp))
            else Text(k, fontSize = 22.sp, fontWeight = if (isOp || isEq) FontWeight.SemiBold else FontWeight.Medium, color = fg)
        }
    }
}
