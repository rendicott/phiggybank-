package com.bitester.phiggybank

import android.app.Application
import android.content.Context
import androidx.compose.runtime.*
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal

private const val BASE_URL = "https://phiggybank.bytester.net"
private val Context.session by preferencesDataStore("session")
private val tokenKey = stringPreferencesKey("token")

private fun seenDateKey(username: String) = stringPreferencesKey("seen_date_$username")
private fun seenBalanceKey(username: String) = stringPreferencesKey("seen_balance_$username")
private data class Seen(val date: String, val balance: BigDecimal)

private class ApiError(val status: Int, message: String) : IOException(message)

private class Api {
    @Volatile var token: String? = null
    private val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val request = chain.request()
            val bearer = token
            chain.proceed(if (bearer == null) request else request.newBuilder()
                .header("Authorization", "Bearer $bearer").build())
        }.build()

    suspend fun call(path: String, data: JSONObject? = null, put: Boolean = false) =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url("$BASE_URL/api/v1/$path")
            if (data != null) {
                val body = data.toString().toRequestBody("application/json".toMediaType())
                if (put) request.put(body) else request.post(body)
            }
            client.newCall(request.build()).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val message = runCatching { JSONObject(raw).getString("message") }.getOrNull()
                    throw ApiError(response.code, message ?: "Request failed (${response.code})")
                }
                if (raw.isBlank()) JSONObject() else JSONObject(raw)
            }
        }
}

data class Child(val username: String, val name: String, val balance: BigDecimal)
data class Entry(val title: String, val date: String, val amount: BigDecimal? = null)
data class Home(
    val username: String,
    val name: String,
    val balance: BigDecimal?,
    val adults: List<String>,
    val children: List<Child>,
    val transactions: List<Entry>,
    val unread: Int
)

private fun JSONArray?.indices() = 0 until (this?.length() ?: 0)
private fun JSONObject.money(key: String) = getString(key).toBigDecimal()

private fun JSONObject.home(): Home {
    val account = getJSONObject("account")
    val adults = account.optJSONArray("linkedAdults")
    val children = optJSONArray("children")
    val transactions = optJSONArray("recentTransactions")
    return Home(
        account.getString("username"),
        account.getString("fullName"),
        if (account.getString("accountType") == "child") money("balance") else null,
        adults.indices().map { adults!!.getString(it) },
        children.indices().map {
            val child = children!!.getJSONObject(it)
            Child(child.getString("username"), child.getString("fullName"), child.money("balance"))
        },
        transactions.indices().map {
            val tx = transactions!!.getJSONObject(it)
            val deposit = tx.getString("type") == "deposit"
            val action = if (deposit) "Deposit" else "Withdrawal"
            Entry("$action by @${tx.getString("byUsername")}", tx.getString("createdAt"),
                tx.money("amount").let { value -> if (deposit) value else -value })
        },
        getInt("unreadNotifications")
    )
}

class Bank(application: Application) : AndroidViewModel(application) {
    private val store = application.session
    private val api = Api()
    private var seen: Seen? = null
    val messages = Channel<String>(Channel.UNLIMITED)
    var signedIn by mutableStateOf<Boolean?>(null)
        private set
    var home by mutableStateOf<Home?>(null)
        private set
    var notifications by mutableStateOf<List<Entry>?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    init {
        runRequest {
            try {
                api.token = store.data.first()[tokenKey]
            } finally {
                signedIn = api.token != null
            }
            if (signedIn == true) reload()
        }
    }

    private suspend fun clear() {
        api.token = null
        seen = null
        home = null
        notifications = null
        signedIn = false
        store.edit { it.remove(tokenKey) }
    }

    private fun runRequest(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.trySend(e.message ?: "Unable to complete request")
                if (e is ApiError && e.status == 401 && api.token != null) {
                    try {
                        clear()
                    } catch (failure: IOException) {
                        messages.trySend("Could not remove the saved session")
                    }
                }
            } finally {
                busy = false
            }
        }
    }

    fun authenticate(register: Boolean, data: JSONObject) = runRequest {
        val path = if (register) "auth/register" else "auth/login"
        val token = api.call(path, data).getString("token")
        store.edit { it[tokenKey] = token }
        api.token = token
        signedIn = true
        reload()
    }

    fun logout() = runRequest {
        try {
            api.call("auth/logout", JSONObject())
        } finally {
            clear()
        }
    }

    private suspend fun reload() {
        val loaded = api.call("me").home()
        if (loaded.balance != null && seen == null) {
            val prefs = store.data.first()
            val date = prefs[seenDateKey(loaded.username)]
            val balance = prefs[seenBalanceKey(loaded.username)]?.toBigDecimalOrNull()
            if (date != null && balance != null) seen = Seen(date, balance)
        }
        home = loaded
    }

    internal fun previousBalance(home: Home): BigDecimal? {
        val newest = home.transactions.firstOrNull() ?: return null
        // PiggyBank subtracts this from the current balance, giving the full net
        // even when the missed transactions exceed the recent history window.
        return seen?.takeIf { newest.date > it.date }?.balance
    }

    internal fun markShown(home: Home) {
        val balance = home.balance ?: return
        // An empty date records a first visit before the child's first transaction.
        val current = Seen(home.transactions.firstOrNull()?.date.orEmpty(), balance)
        if (current == seen || current.date < (seen?.date ?: "")) return
        seen = current
        viewModelScope.launch {
            try {
                store.edit {
                    it[seenDateKey(home.username)] = current.date
                    it[seenBalanceKey(home.username)] = balance.toPlainString()
                }
            } catch (e: IOException) {
                messages.trySend("Could not save the last shown balance")
            }
        }
    }

    fun refresh() = runRequest { reload() }

    fun saveLinks(adults: List<String>) = runRequest {
        api.call("me/links", JSONObject().put("adults", JSONArray(adults)), put = true)
        home = home?.copy(adults = adults)
        messages.trySend("Linked adults updated")
    }

    fun transfer(amount: BigDecimal, withdraw: Boolean, child: Child?) = runRequest {
        val data = JSONObject().put("amount", amount.toPlainString())
        if (child == null) {
            data.put("type", if (withdraw) "withdrawal" else "deposit")
            api.call("transactions", data)
        } else {
            api.call("children/${child.username}/deposit", data)
        }
        messages.trySend(if (withdraw) "Withdrawal recorded" else "Deposit recorded")
        home = null
        reload()
    }

    fun readNotifications() = runRequest {
        notifications = null
        val list = api.call("notifications").getJSONArray("notifications")
        notifications = list.indices().map {
            val item = list.getJSONObject(it)
            Entry(item.getString("message"), item.getString("createdAt"))
        }
        api.call("notifications/read-all", JSONObject())
        home = home?.copy(unread = 0)
    }
}
