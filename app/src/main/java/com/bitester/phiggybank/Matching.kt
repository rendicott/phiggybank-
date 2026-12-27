package com.bitester.phiggybank

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.LocalDate
import java.time.MonthDay
import java.time.YearMonth
import java.time.ZoneOffset

@Composable
internal fun ChildMatchingFunds(bank: Bank) {
    Text("Matching funds", style = MaterialTheme.typography.titleLarge)
    if (bank.matches.isEmpty()) Text("Invitations from your linked adults will appear here.")
    FundList(bank, adult = false)
}

@Composable
internal fun AdultMatchingFunds(children: List<Child>, bank: Bank) {
    var creating by rememberSaveable { mutableStateOf(false) }
    Text("Matching funds", style = MaterialTheme.typography.titleLarge)
    if (children.isNotEmpty()) {
        if (creating) {
            MatchForm(children, bank) { creating = false }
        } else {
            OutlinedButton({ creating = true }, enabled = !bank.busy) { Text("Start a matching fund") }
        }
    }
    FundList(bank, adult = true)
}

private fun parseDate(value: String): LocalDate? =
    value.takeIf { it.length == 10 }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        ?.takeIf { it.year > 0 }

private val presets = listOf("Christmas", "Birthday", "Monthly", "Custom")

private fun defaultName(preset: String) = if (preset == "Custom") "Matching Fund" else "$preset Fund"

private fun resolveDates(
    preset: String, start: LocalDate, end: LocalDate, day: Int?, birthday: String, custom: String
): List<String> {
    val dates = when (preset) {
        "Custom" -> {
            val entries = custom.split(',').map { parseDate(it.trim()) ?: return emptyList() }
            if (entries.size !in 1..24 || entries.distinct().size != entries.size ||
                entries.any { it !in start..end }) return emptyList()
            entries.sorted()
        }
        "Monthly" -> {
            if (day == null || day !in 1..31) return emptyList()
            val last = YearMonth.from(end)
            generateSequence(YearMonth.from(start)) { it.plusMonths(1) }
                .takeWhile { it <= last }
                .filter { it.isValidDay(day) }
                .map { it.atDay(day) }.toList()
        }
        else -> {
            val date = if (preset == "Christmas") MonthDay.of(12, 25)
                else runCatching { MonthDay.parse("--$birthday") }.getOrNull() ?: return emptyList()
            (start.year..end.year).filter { date.isValidYear(it) }.map { date.atYear(it) }
        }
    }
    return dates.filter { it in start..end }.map { it.toString() }
}

@Composable
private fun MatchForm(children: List<Child>, bank: Bank, close: () -> Unit) {
    val today = LocalDate.now(ZoneOffset.UTC)
    var username by rememberSaveable { mutableStateOf(children.first().username) }
    var preset by rememberSaveable { mutableStateOf(presets.first()) }
    var name by rememberSaveable(preset) { mutableStateOf(defaultName(preset)) }
    var birthday by rememberSaveable { mutableStateOf("") }
    var custom by rememberSaveable { mutableStateOf("") }
    var percent by rememberSaveable { mutableStateOf("") }
    var cap by rememberSaveable { mutableStateOf("") }
    var day by rememberSaveable { mutableStateOf("") }
    var start by rememberSaveable { mutableStateOf(today.toString()) }
    var end by rememberSaveable { mutableStateOf(today.plusYears(1).toString()) }
    val pct = percent.toIntOrNull()?.takeIf { it in 1..100 }
    val limit = parseAmount(cap)?.takeIf { it <= BigDecimal("10000") }
    val countDay = day.toIntOrNull()?.takeIf { it in 1..31 }
    val startDate = parseDate(start)
    val endDate = parseDate(end)
    val dates = remember(preset, startDate, endDate, countDay, birthday, custom) {
        if (startDate == null || endDate == null || endDate < startDate) emptyList()
        else resolveDates(preset, startDate, endDate, countDay, birthday, custom)
    }
    val dateError = when {
        startDate == null || endDate == null -> "Enter dates as YYYY-MM-DD."
        endDate < startDate -> "End date must be on or after the start date."
        endDate < today -> "End date cannot be in the past."
        dates.isEmpty() && preset == "Custom" -> "Enter 1–24 unique dates within the term."
        dates.isEmpty() -> "Choose a valid count date within the term."
        else -> null
    }

    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Start a matching fund", style = MaterialTheme.typography.titleMedium)
            Text("Choose a child")
            children.forEach { child ->
                val selected = if (child.username == username) "✓ " else ""
                OutlinedButton({ username = child.username }, Modifier.fillMaxWidth()) {
                    Text("$selected${child.name} (@${child.username})")
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                presets.forEach { option ->
                    FilterChip(selected = preset == option, onClick = { preset = option },
                        label = { Text(option) })
                }
            }
            MatchField("Fund name (1–60 characters)", name, { name = it }, name.trim().length !in 1..60)
            MatchField("Match percent (1–100)", percent, { percent = it }, pct == null, KeyboardType.Number)
            MatchField("Cap ($, up to 10,000)", cap, { cap = it }, limit == null, KeyboardType.Decimal)
            MatchField("Start date (YYYY-MM-DD)", start, { start = it }, startDate == null)
            MatchField("End date (YYYY-MM-DD)", end, { end = it }, endDate == null)
            when (preset) {
                "Birthday" -> MatchField("Birthday (MM-DD)", birthday, { birthday = it },
                    parseDate("2000-$birthday") == null)
                "Monthly" -> MatchField("Count day (1–31)", day, { day = it }, countDay == null, KeyboardType.Number)
                "Custom" -> MatchField("Dates (YYYY-MM-DD, comma-separated)", custom,
                    { custom = it }, dates.isEmpty())
            }
            if (dateError != null) {
                Text(dateError, color = MaterialTheme.colorScheme.error)
            } else {
                Text("Count dates (UTC): ${dates.joinToString(limit = 4, truncated = "…")}",
                    style = MaterialTheme.typography.bodySmall)
            }
            Row {
                Button(onClick = {
                    if (pct != null && limit != null) {
                        bank.createMatch(username, preset.lowercase(), name.trim(), pct, limit, start, end,
                            countDay = countDay.takeIf { preset == "Monthly" },
                            birthday = birthday.takeIf { preset == "Birthday" },
                            countDates = dates.takeIf { preset == "Custom" })
                        close()
                    }
                }, enabled = !bank.busy && children.any { it.username == username } &&
                    pct != null && limit != null && name.trim().length in 1..60 && dateError == null) {
                    Text("Send invitation")
                }
                TextButton(close) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun MatchField(
    label: String, value: String, update: (String) -> Unit, invalid: Boolean,
    keyboard: KeyboardType = KeyboardType.Text
) {
    OutlinedTextField(value, update, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(label) }, isError = value.isNotEmpty() && invalid,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard))
}

// Only the latest date stays open, including the final date after the term.
private fun Match.dueDate(today: String): String? {
    if (status != "active") return null
    val latest = countDates.lastOrNull { it <= today } ?: return null
    return latest.takeIf { counts.none { count -> count.countDate == latest } }
}

@Composable
private fun FundList(bank: Bank, adult: Boolean) {
    val today = LocalDate.now(ZoneOffset.UTC).toString()
    bank.matches.forEach { fund ->
        key(fund.id) {
            val other = if (adult) fund.childUsername else fund.adultUsername
            val due = fund.dueDate(today)
            val closed = fund.status == "declined" || fund.status == "cancelled"
            if (closed || fund.expired) {
                val status = if (closed) fund.status else "expired"
                Text("${fund.name} · @$other · $status · ${fund.matched.dollars()} of ${fund.cap.dollars()} matched",
                    style = MaterialTheme.typography.bodySmall)
                if (!closed) {
                    if (due != null) CountDue(fund, due, bank)
                    ExpectedMatches(fund, adult, bank)
                }
                if (fund.counts.any { it.status != "expected" }) {
                    var expanded by rememberSaveable { mutableStateOf(false) }
                    TextButton({ expanded = !expanded }) {
                        Text(if (expanded) "Hide history" else "Show count history")
                    }
                    if (expanded) CountHistory(fund)
                }
            } else {
                FundCard(fund, other, adult, due, bank)
            }
        }
    }
}

@Composable
private fun FundCard(fund: Match, other: String, adult: Boolean, due: String?, bank: Bank) {
    var accepting by rememberSaveable { mutableStateOf(false) }
    var cancelling by rememberSaveable { mutableStateOf(false) }
    val invited = fund.status == "invited"
    val status = when {
        invited && adult -> "Invitation sent"
        invited -> "Invitation"
        else -> "Active"
    }
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(fund.name, style = MaterialTheme.typography.titleMedium)
            Text("@$other · $status")
            Text("${fund.matchPct}% of each increase, up to ${fund.cap.dollars()}")
            Text("${fund.startDate} to ${fund.endDate} · ${fund.preset.replaceFirstChar { it.uppercase() }}")
            Text("Count dates (UTC): ${fund.countDates.joinToString()}", style = MaterialTheme.typography.bodySmall)
            if (invited) {
                if (!adult) {
                    Row {
                        Button({ accepting = true }, enabled = !bank.busy) { Text("Accept") }
                        TextButton({ bank.respondMatch(fund.id, false) }, enabled = !bank.busy) {
                            Text("Decline")
                        }
                    }
                }
            } else {
                Text("${fund.matched.dollars()} of ${fund.cap.dollars()} matched")
                LinearProgressIndicator(
                    progress = { (fund.matched.toFloat() / fund.cap.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                fund.lastCount?.let { Text("Last count: ${it.dollars()}") }
                if (due != null) CountDue(fund, due, bank)
                ExpectedMatches(fund, adult, bank)
                CountHistory(fund)
            }
            if (adult || !invited) {
                TextButton({ cancelling = true }, enabled = !bank.busy) { Text("Cancel fund") }
            }
        }
    }
    if (accepting && invited) {
        CountPrompt(fund, true, bank, dismiss = { accepting = false })
    }
    if (cancelling) {
        AlertDialog(onDismissRequest = { cancelling = false },
            title = { Text("Cancel fund with @$other?") },
            text = { Text("This ends the fund and declines any expected matches.") },
            confirmButton = {
                Button({
                    cancelling = false
                    bank.cancelMatch(fund.id)
                }, enabled = !bank.busy) { Text("Cancel fund") }
            },
            dismissButton = { TextButton({ cancelling = false }) { Text("Keep fund") } })
    }
}

@Composable
private fun CountDue(fund: Match, date: String, bank: Bank) {
    var counting by rememberSaveable(date) { mutableStateOf(false) }
    Text("Count due for $date (UTC)", color = MaterialTheme.colorScheme.primary)
    OutlinedButton({ counting = true }, enabled = !bank.busy) { Text("Record count") }
    if (counting) CountPrompt(fund, false, bank) { counting = false }
}

@Composable
private fun ExpectedMatches(fund: Match, adult: Boolean, bank: Bank) {
    fund.counts.filter { it.status == "expected" }.forEach { count ->
        HorizontalDivider()
        val amount = count.match.dollars()
        Text(if (adult) "Pay $amount to @${fund.childUsername}"
            else "Match to expect: $amount from @${fund.adultUsername}",
            style = MaterialTheme.typography.titleMedium)
        Text("${count.countDate} · ${count.previous.dollars()} → ${count.counted.dollars()}")
        if (adult) {
            TextButton({ bank.declineCount(fund.id, count.id) }, enabled = !bank.busy) {
                Text("Decline")
            }
        } else {
            if (count.id in bank.depositedCountIds) {
                Text("Deposit recorded. Mark this match received.")
            } else {
                Text("Once you have the money, deposit it here. Already deposited it? Just mark it received.")
                Button({ bank.depositAndReceiveMatch(fund, count) }, enabled = !bank.busy) {
                    Text("Deposit & mark received")
                }
            }
            TextButton({ bank.receiveMatch(fund.id, count.id) }, enabled = !bank.busy) {
                Text("Mark received")
            }
        }
    }
}

@Composable
private fun CountHistory(fund: Match) {
    val history = fund.counts.filter { it.status != "expected" }
    if (history.isNotEmpty()) {
        HorizontalDivider()
        Text("Count history", style = MaterialTheme.typography.titleMedium)
        history.sortedByDescending { it.countDate }.forEach { count ->
            val result = if (count.status == "no_match") "No match"
                else "${count.match.dollars()} ${count.status}"
            Text("${count.countDate} · ${count.counted.dollars()} counted · $result",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CountPrompt(fund: Match, invited: Boolean, bank: Bank, dismiss: () -> Unit) {
    var input by rememberSaveable(fund.id, invited) {
        mutableStateOf(if (invited) "" else fund.lastCount?.toPlainString().orEmpty())
    }
    val amount = parseAmount(input, allowZero = true)
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(if (invited) "Accept invitation" else "Record count") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("How much is in the real piggy bank or savings account? Zero is OK.")
                MatchField(if (invited) "Starting count ($)" else "Current count ($)",
                    input, { input = it }, amount == null, KeyboardType.Decimal)
            }
        },
        confirmButton = {
            Button({
                if (amount != null) {
                    dismiss()
                    if (invited) bank.respondMatch(fund.id, true, amount)
                    else bank.recordCount(fund.id, amount)
                }
            }, enabled = !bank.busy && amount != null) {
                Text(if (invited) "Accept" else "Record count")
            }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } })
}
