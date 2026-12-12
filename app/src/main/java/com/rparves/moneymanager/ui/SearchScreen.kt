package com.rparves.moneymanager.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rparves.moneymanager.app
import com.rparves.moneymanager.ui.theme.LocalExtra
import kotlinx.coroutines.flow.flowOf
import java.time.LocalDate
import java.time.YearMonth

/** Kept by AppRoot so the query and filters survive opening a result and coming back. */
@Stable
class SearchState {
    var query by mutableStateOf("")
    var type by mutableIntStateOf(0)   // 0 all, 1 expenses, 2 income
    var period by mutableIntStateOf(0) // 0 any time, 1 this month, 2 last 3 months, 3 this year
    fun reset() { query = ""; type = 0; period = 0 }
}

private val typeLabels = listOf("All", "Expenses", "Income")
private val periodLabels = listOf("Any time", "This month", "Last 3 months", "This year")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(state: SearchState, onBack: () -> Unit, onEdit: (Long) -> Unit) {
    val app = LocalContext.current.app()
    val dao = app.dao
    val cur = app.prefs.currency
    val ex = LocalExtra.current
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    val q = state.query.trim()
    val flow = remember(q) {
        if (q.isEmpty()) flowOf(emptyList())
        else dao.find("%$q%", parseMinor(q) ?: -1L)
    }
    val found by flow.collectAsState(emptyList())
    val cats by remember { dao.categories() }.collectAsState(emptyList())

    val today = LocalDate.now()
    val from: Long? = when (state.period) {
        1 -> YearMonth.from(today).atDay(1).startMillis()
        2 -> YearMonth.from(today).minusMonths(2).atDay(1).startMillis()
        3 -> today.withDayOfYear(1).startMillis()
        else -> null
    }
    val rows = found.filter { r ->
        (state.type == 0 || (state.type == 2) == r.t.isIncome) && (from == null || r.t.date >= from)
    }
    val inc = rows.filter { it.t.isIncome }.sumOf { it.t.amount }
    val exp = rows.filter { !it.t.isIncome }.sumOf { it.t.amount }

    LaunchedEffect(Unit) { if (state.query.isEmpty()) runCatching { focus.requestFocus() } }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            OutlinedTextField(
                value = state.query, onValueChange = { state.query = it.take(60) },
                modifier = Modifier.weight(1f).focusRequester(focus), singleLine = true,
                placeholder = { Text("Search note, category, account or amount") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = {
                    if (state.query.isNotEmpty()) IconButton(onClick = { state.query = ""; runCatching { focus.requestFocus() } }) {
                        Icon(Icons.Filled.Close, contentDescription = "Clear search")
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                shape = RoundedCornerShape(14.dp),
            )
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            typeLabels.forEachIndexed { i, l ->
                FilterChip(selected = state.type == i, onClick = { state.type = i }, label = { Text(l, fontWeight = FontWeight.SemiBold) })
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            periodLabels.forEachIndexed { i, l ->
                FilterChip(selected = state.period == i, onClick = { state.period = i }, label = { Text(l, fontWeight = FontWeight.SemiBold) })
            }
        }

        when {
            q.isEmpty() -> {
                // Quick picks: tap a category to search for it
                val picks = cats.filter { it.parentId == null }.sortedBy { it.isIncome }
                Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Try a category", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = ex.muted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        picks.forEach { c ->
                            AssistChip(
                                onClick = { state.query = c.name; keyboard?.hide() },
                                label = { Text(c.name) },
                                leadingIcon = { CategoryBadge(c.name, c.color, 20.dp) },
                            )
                        }
                    }
                    Text("You can also type an amount, like 250 or 1200.50.", fontSize = 12.sp, color = ex.muted)
                }
            }
            rows.isEmpty() -> {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "No transactions match “$q”" + if (state.type != 0 || state.period != 0) " with these filters." else ".",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                    )
                }
            }
            else -> {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile("Results", rows.size.toString() + if (found.size >= 500) "+" else "", MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
                    StatTile("Income", money(inc, cur), ex.income, Modifier.weight(1f))
                    StatTile("Expenses", money(exp, cur), ex.expense, Modifier.weight(1f))
                }
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    rows.groupBy { it.t.date.toLocalDate() }.forEach { (d, list) ->
                        item(key = d.toString()) { DayGroup(d, list, cur, onEdit) }
                    }
                }
            }
        }
    }
}
