package com.bitester.phiggybank

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private val bank by viewModels<Bank>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = colorResource(R.color.berry),
                background = colorResource(R.color.cream),
                surface = colorResource(R.color.cream)
            )) { BankApp(bank) }
        }
    }
}

@Composable
private fun BankApp(bank: Bank) {
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(bank) {
        for (message in bank.messages) launch { snack.showSnackbar(message) }
    }
    Scaffold(snackbarHost = { SnackbarHost(snack) }) { padding ->
        Box(Modifier.padding(padding).imePadding().fillMaxSize()) {
            val signedIn = bank.signedIn
            if (signedIn != null) key(signedIn) {
                val nav = rememberNavController()
                NavHost(nav, startDestination = if (signedIn) "home" else "login") {
                    if (!signedIn) {
                        composable("login") { Auth(bank, false) { nav.navigate("register") } }
                        composable("register") { Auth(bank, true) { nav.popBackStack() } }
                    } else {
                        composable("home") {
                            Dashboard(bank) { nav.navigate(it) }
                        }
                        composable("notifications") {
                            LaunchedEffect(bank) {
                                snapshotFlow { bank.busy }.first { !it }
                                bank.readNotifications()
                            }
                            Page("Notifications", { nav.popBackStack() }) {
                                TextButton(onClick = bank::readNotifications, enabled = !bank.busy) {
                                    Text("Refresh")
                                }
                                bank.notifications?.let { Entries(it, "No notifications yet") }
                            }
                        }
                        composable("settings") {
                            Page("Settings", { nav.popBackStack() }) {
                                val home = bank.home
                                if (home?.balance != null) {
                                    var links by remember(home.adults) { mutableStateOf(home.adults) }
                                    AdultPicker(links) { links = it }
                                    Button(onClick = { bank.saveLinks(links) },
                                        enabled = !bank.busy && links.isNotEmpty() && links != home.adults) {
                                        Text("Save links")
                                    }
                                }
                                OutlinedButton(onClick = bank::logout, enabled = !bank.busy) {
                                    Text("Log out")
                                }
                            }
                        }
                    }
                }
            }
            if (bank.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun Page(title: String, back: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (back != null) TextButton(onClick = back) { Text("‹ Back") }
        Text(title, style = MaterialTheme.typography.headlineLarge, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

private val usernamePattern = Regex("[a-z0-9._-]{3,32}")
private val phonePattern = Regex("[+][1-9][0-9]{1,14}")

@Composable
private fun AdultPicker(links: List<String>, update: (List<String>) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val name = input.trim().lowercase()
    Text("Link at least one adult", style = MaterialTheme.typography.titleMedium)
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(input, { input = it }, Modifier.weight(1f), singleLine = true,
            label = { Text("Adult username") })
        TextButton(onClick = {
            update(links + name)
            input = ""
        }, enabled = name.matches(usernamePattern) && name !in links) { Text("Add") }
    }
    links.forEach { adult ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("@$adult", Modifier.weight(1f))
            TextButton(onClick = { update(links - adult) }) { Text("Remove") }
        }
    }
}

@Composable
private fun Auth(bank: Bank, register: Boolean, switch: () -> Unit) {
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var fullName by rememberSaveable { mutableStateOf("") }
    var child by rememberSaveable { mutableStateOf(true) }
    var phone by rememberSaveable { mutableStateOf("") }
    var adults by rememberSaveable { mutableStateOf(listOf<String>()) }
    val user = username.trim().lowercase()
    val validPhone = phone.isBlank() || phone.trim().matches(phonePattern)
    val valid = user.matches(usernamePattern) && password.isNotEmpty() &&
        (!register || fullName.isNotBlank() && (if (child) adults.isNotEmpty() else validPhone))

    Page(if (register) "Create account" else stringResource(R.string.app_name)) {
        if (register) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(child, { child = it })
                Text("Child")
                Checkbox(!child, { child = !it })
                Text("Adult")
            }
            OutlinedTextField(fullName, { fullName = it }, Modifier.fillMaxWidth(),
                label = { Text("Full name") }, singleLine = true)
        } else Text(stringResource(R.string.tagline))
        OutlinedTextField(username, { username = it },
            Modifier.fillMaxWidth().semantics {
                contentType = if (register) ContentType.NewUsername else ContentType.Username
            },
            label = { Text("Username") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            supportingText = { Text("3–32 letters, digits, dots, underscores or hyphens") })
        OutlinedTextField(password, { password = it },
            Modifier.fillMaxWidth().semantics {
                contentType = if (register) ContentType.NewPassword else ContentType.Password
            },
            label = { Text("Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = if (register) ImeAction.Next else ImeAction.Done
            ))
        if (register) {
            if (child) AdultPicker(adults) { adults = it }
            else OutlinedTextField(phone, { phone = it }, Modifier.fillMaxWidth(),
                label = { Text("SMS number (optional)") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                isError = !validPhone, supportingText = { Text("Include country code, e.g. +12125550123") })
        }
        Button(onClick = {
            val data = JSONObject().put("username", user).put("password", password)
            if (register) {
                data.put("fullName", fullName.trim()).put("accountType", if (child) "child" else "adult")
                if (child) data.put("linkedAdults", JSONArray(adults))
                else if (phone.isNotBlank()) data.put("phoneNumber", phone.trim())
            }
            bank.authenticate(register, data)
        }, modifier = Modifier.fillMaxWidth(), enabled = valid && !bank.busy) {
            Text(if (register) "Register" else "Log in")
        }
        TextButton(onClick = switch, enabled = !bank.busy) {
            Text(if (register) "Back to login" else "Create an account")
        }
    }
}
