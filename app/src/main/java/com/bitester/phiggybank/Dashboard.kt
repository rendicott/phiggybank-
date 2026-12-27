package com.bitester.phiggybank

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

internal fun BigDecimal.dollars() = NumberFormat.getCurrencyInstance(Locale.US).format(this)

internal fun localDate(value: String) = runCatching {
    OffsetDateTime.parse(value).atZoneSameInstant(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT))
}.getOrDefault(value)

@Composable
fun Entries(entries: List<Entry>, empty: String) {
    if (entries.isEmpty()) Text(empty)
    entries.forEach { entry ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(entry.title)
                Text(localDate(entry.date), style = MaterialTheme.typography.bodySmall)
            }
            entry.amount?.let {
                Text(it.dollars(), style = MaterialTheme.typography.titleMedium,
                    color = if (it.signum() < 0) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary)
            }
        }
        HorizontalDivider()
    }
}

@Composable
fun Dashboard(bank: Bank, navigate: (String) -> Unit) {
    val home = bank.home
    var startedBefore by rememberSaveable { mutableStateOf(false) }
    LifecycleStartEffect(bank) {
        // Authentication and session restoration already fetch the initial dashboard.
        if (startedBefore && bank.home?.balance != null) bank.refresh()
        startedBefore = true
        onStopOrDispose { }
    }
    Page(home?.let { "Hi, ${it.name}" } ?: "Phiggy Bank") {
        Row {
            TextButton(onClick = bank::refresh, enabled = !bank.busy) { Text("Refresh") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { navigate("settings") }) { Text("Settings") }
        }
        if (home == null) return@Page
        OutlinedButton(onClick = { navigate("notifications") }, enabled = !bank.busy) {
            Text("Notifications")
            if (home.unread > 0) {
                Spacer(Modifier.width(8.dp))
                Badge { Text(home.unread.toString()) }
            }
        }
        if (home.balance != null) ChildHome(home, home.balance, bank)
        else AdultHome(home.children, bank)
    }
}

@Composable
private fun ChildHome(home: Home, balance: BigDecimal, bank: Bank) {
    val piggyBank = remember(home.username) {
        PiggyBankState().apply { lastBalance = bank.previousBalance(home) }
    }
    var withdrawal by rememberSaveable { mutableStateOf<Boolean?>(null) }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary)) {
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Text("My balance")
            Text(balance.dollars(), style = MaterialTheme.typography.displayMedium)
        }
    }
    PiggyBank(balance, piggyBank)
    LaunchedEffect(home.username, home.transactions.firstOrNull()?.date, balance) {
        bank.markShown(home)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button({ withdrawal = false }, Modifier.weight(1f), enabled = !bank.busy) { Text("Deposit") }
        OutlinedButton({ withdrawal = true }, Modifier.weight(1f), enabled = !bank.busy) { Text("Withdraw") }
    }
    ChildMatchingFunds(bank)
    Text("Recent transactions", style = MaterialTheme.typography.titleLarge)
    Entries(home.transactions, "Your first deposit will appear here.")
    withdrawal?.let { withdraw ->
        AmountPrompt(balance, withdraw, null, { withdrawal = null }) {
            withdrawal = null
            bank.transfer(it, withdraw, null)
        }
    }
}

@Composable
private fun AdultHome(children: List<Child>, bank: Bank) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    Text("Linked children", style = MaterialTheme.typography.titleLarge)
    if (children.isEmpty()) Text("Children can link to you using your username.")
    children.forEach { child ->
        Card(onClick = { selected = child.username }, enabled = !bank.busy) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(child.name, style = MaterialTheme.typography.titleMedium)
                    Text("@${child.username}")
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(child.balance.dollars(), style = MaterialTheme.typography.titleLarge)
                    Text("Deposit ›", color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
    AdultMatchingFunds(children, bank)
    children.find { it.username == selected }?.let { child ->
        AmountPrompt(child.balance, false, child, { selected = null }) {
            selected = null
            bank.transfer(it, false, child)
        }
    }
}

private val amountPattern = Regex("""(?:[0-9]+(?:[.][0-9]{0,2})?|[.][0-9]{1,2})""")

internal fun parseAmount(input: String, allowZero: Boolean = false): BigDecimal? = input.replace(',', '.')
    .takeIf { it.matches(amountPattern) }
    ?.toBigDecimalOrNull()
    ?.takeIf { it.signum() > 0 || (allowZero && it.signum() == 0) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AmountPrompt(
    balance: BigDecimal, withdraw: Boolean, child: Child?,
    dismiss: () -> Unit, submit: (BigDecimal) -> Unit
) {
    var input by rememberSaveable { mutableStateOf("") }
    val amount = parseAmount(input)
    val error = when {
        amount == null -> "Enter a positive amount with up to two decimal places."
        withdraw && amount > balance -> "Insufficient funds. Available balance is ${balance.dollars()}."
        else -> null
    }
    val action = if (withdraw) "Withdraw" else "Deposit"
    val field: @Composable () -> Unit = {
        OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Amount ($)") }, isError = input.isNotEmpty() && error != null,
            supportingText = { if (input.isNotEmpty() && error != null) Text(error) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
    }
    val confirm: @Composable () -> Unit = {
        Button(onClick = { amount?.let(submit) }, enabled = error == null) { Text(action) }
    }
    if (child == null) {
        AlertDialog(onDismissRequest = dismiss, title = { Text(action) }, text = field,
            confirmButton = confirm, dismissButton = { TextButton(dismiss) { Text("Cancel") } })
    } else {
        ModalBottomSheet(onDismissRequest = dismiss) {
            Column(Modifier.padding(20.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Deposit for ${child.name}", style = MaterialTheme.typography.titleLarge)
                field()
                confirm()
            }
        }
    }
}
