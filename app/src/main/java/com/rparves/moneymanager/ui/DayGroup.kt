package com.rparves.moneymanager.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rparves.moneymanager.data.TxnRow
import com.rparves.moneymanager.ui.theme.LocalExtra
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * One day of transactions in the classic daily-ledger layout:
 * big day number, weekday chip, month.year, the day's income and expense totals,
 * then one row per entry: category/subcategory | note/account | amount.
 */
@Composable
fun DayGroup(d: LocalDate, rows: List<TxnRow>, cur: String, onEdit: (Long) -> Unit) {
    val ex = LocalExtra.current
    val inc = rows.filter { it.t.isIncome }.sumOf { it.t.amount }
    val out = rows.filter { !it.t.isIncome }.sumOf { it.t.amount }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
        HorizontalDivider(color = ex.border)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
                .semantics(mergeDescendants = true) { },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(d.dayOfMonth.toString(), fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            val (chipBg, chipFg) = when (d.dayOfWeek) {
                DayOfWeek.SUNDAY -> Color(0xFFE5604C) to Color.White
                DayOfWeek.SATURDAY -> Color(0xFF4A86E8) to Color.White
                else -> ex.ringTrack to MaterialTheme.colorScheme.onSurface
            }
            Text(
                d.fmt("EEE"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = chipFg,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(chipBg).padding(horizontal = 7.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(d.fmt("MM.yyyy"), fontSize = 13.sp, color = ex.muted, modifier = Modifier.weight(1f))
            Text(money(inc, cur), fontSize = 13.sp, color = ex.income, fontWeight = FontWeight.Medium)
            Spacer(Modifier.width(14.dp))
            Text(money(out, cur), fontSize = 13.sp, color = ex.expense, fontWeight = FontWeight.Medium)
        }
        HorizontalDivider(color = ex.border)
        rows.forEach { r -> LedgerRow(r, cur) { onEdit(r.t.id) } }
        HorizontalDivider(color = ex.border)
    }
}

@Composable
private fun LedgerRow(r: TxnRow, cur: String, onClick: () -> Unit) {
    val ex = LocalExtra.current
    val desc = listOfNotNull(r.catName, r.subName, r.t.note.ifBlank { null }, r.accName).joinToString(", ") +
        ", " + (if (r.t.isIncome) "income " else "expense ") + money(r.t.amount, cur)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .semantics(mergeDescendants = true) { contentDescription = desc },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(0.32f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(r.catName ?: "Other", fontSize = 14.sp, color = ex.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            r.subName?.let { Text(it, fontSize = 12.sp, color = ex.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(0.40f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (r.t.note.isNotBlank()) {
                Text(r.t.note, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(r.accName ?: "", fontSize = 13.sp, color = ex.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Text(
            money(r.t.amount, cur),
            modifier = Modifier.weight(0.28f), textAlign = TextAlign.End,
            fontSize = 15.sp, fontWeight = FontWeight.Medium,
            color = if (r.t.isIncome) ex.income else ex.expense, maxLines = 1,
        )
    }
}
