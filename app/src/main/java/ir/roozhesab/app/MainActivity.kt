package ir.roozhesab.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Telephony
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Image
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.content.ContextCompat
import com.ibm.icu.util.PersianCalendar
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CardbanFontFamily = FontFamily(
    Font(R.font.noto_sans_arabic_regular, FontWeight.Normal),
    Font(R.font.noto_sans_arabic_medium, FontWeight.Medium),
    Font(R.font.noto_sans_arabic_bold, FontWeight.Bold)
)

class MainActivity : ComponentActivity() {
    private lateinit var store: ExpenseStore
    private lateinit var settings: SettingsStore
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ExpenseStore(this)
        settings = SettingsStore(this)
        setContent {
            var darkMode by remember { mutableStateOf(settings.isDarkTheme()) }
            var fontScale by remember { mutableFloatStateOf(settings.fontScale()) }
            val colors = if (darkMode) darkColorScheme(
                primary = Color(0xFF55D6CC),
                onPrimary = Color(0xFF003733),
                primaryContainer = Color(0xFF075B56),
                onPrimaryContainer = Color(0xFFB7F2EC),
                secondary = Color(0xFF9FCBC6),
                onSecondary = Color(0xFF073734),
                background = Color(0xFF101A22),
                onBackground = Color(0xFFE4EEF2),
                surface = Color(0xFF182630),
                onSurface = Color(0xFFE4EEF2),
                surfaceVariant = Color(0xFF263943),
                onSurfaceVariant = Color(0xFFB7C9CF),
                outline = Color(0xFF526B73)
            ) else lightColorScheme(
                primary = Color(0xFF183B63),
                onPrimary = Color.White,
                primaryContainer = Color(0xFFDCEAF5),
                onPrimaryContainer = Color(0xFF102B45),
                secondary = Color(0xFF087F80),
                onSecondary = Color.White,
                secondaryContainer = Color(0xFFC9F1EC),
                onSecondaryContainer = Color(0xFF073B3B),
                background = Color(0xFFF4F8FA),
                onBackground = Color(0xFF172B38),
                surface = Color(0xFFFFFFFF),
                onSurface = Color(0xFF172B38),
                surfaceVariant = Color(0xFFE8F0F3),
                onSurfaceVariant = Color(0xFF526873),
                outline = Color(0xFFB8C9D0)
            )
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(
                    density = baseDensity.density,
                    fontScale = fontScale
                )
            ) {
            MaterialTheme(colorScheme = colors) {
                CompositionLocalProvider(LocalTextStyle provides LocalTextStyle.current.copy(fontFamily = CardbanFontFamily)) {
                ExpenseScreen(
                    store, settings,
                    { from, until, mappings -> scanSmsRange(from, until, mappings) },
                    ::discoverSmsSenders,
                    ::shareApp,
                    ::contactForSupport,
                    ::openDonation,
                    fontScale,
                    { value -> settings.setFontScale(value); fontScale = settings.fontScale() },
                    darkMode,
                    { enabled -> settings.setDarkTheme(enabled); darkMode = enabled }
                )
                }
            }
            }
        }
    }

    private fun openDonation() { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.coffeete.ir/hadi1355?type=Donate"))) }

    private fun scanSmsRange(from: Long, until: Long, bankMappings: Map<String, String>): ScanResult {
        val excluded = settings.excludedSenders()
        val rows = mutableListOf<Triple<String?, String, Long>>()
        contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf("address", "body", "date"),
            "date >= ? AND date < ?",
            arrayOf(from.toString(), until.toString()),
            "date ASC"
        )?.use { c ->
            while (c.moveToNext()) rows += Triple(c.getString(0), c.getString(1) ?: "", c.getLong(2))
        }
        var added = 0
        var ignored = 0
        rows.forEach { (sender, body, time) ->
            val candidate = SmsExpenseParser.parseDebit(sender, body, time, bankMappings.keys, bankMappings, excluded)
                ?: run { ignored++; return@forEach }
            val occurredAt = candidate.persianDate?.toTimestamp(candidate.timestamp) ?: candidate.timestamp
            if (store.upsertSms(candidate.amount, occurredAt, candidate.fingerprint, sender.orEmpty(), candidate.bankName)) added++ else ignored++
        }
        return ScanResult(added, ignored)
    }

    /** Discover only transaction senders seen in the current Persian calendar year.
     * The date predicate is pushed into the SMS provider query so old inbox history is never loaded. */
    private fun discoverSmsSenders(): List<String> {
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val mappings = settings.bankMappings()
        val excluded = settings.excludedSenders()
        val now = System.currentTimeMillis()
        val currentPersianYear = PersianCalendar().apply { timeInMillis = now }.get(PersianCalendar.YEAR)
        val yearStart = PersianCalendar().apply {
            clear()
            set(PersianCalendar.YEAR, currentPersianYear)
            set(PersianCalendar.MONTH, 0)
            set(PersianCalendar.DAY_OF_MONTH, 1)
            set(PersianCalendar.HOUR_OF_DAY, 0)
            set(PersianCalendar.MINUTE, 0)
            set(PersianCalendar.SECOND, 0)
            set(PersianCalendar.MILLISECOND, 0)
        }.timeInMillis
        val result = linkedSetOf<String>()
        contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf("address", "body", "date"),
            "date >= ? AND date <= ?",
            arrayOf(yearStart.toString(), now.toString()),
            "date DESC LIMIT 5000"
        )?.use { c ->
            while (c.moveToNext() && result.size < 100) {
                val sender = c.getString(0)?.trim().orEmpty()
                val body = c.getString(1).orEmpty()
                val timestamp = c.getLong(2)
                if (sender.isNotBlank() && SmsExpenseParser.parseDebit(sender, body, timestamp, mappings.keys, mappings, excluded) != null) {
                    result.add(sender)
                }
            }
        }
        return result.toList()
    }

    private fun shareApp() {
        val message = "کارت‌بان؛ مدیریت ساده هزینه‌های روزانه و بررسی پیامک‌های تراکنشی.\n\nطراح و توسعه‌دهنده: هادی متقی\nارتباط در بله: mottaghi1355@\n\nبرای دریافت لینک نسخه رسمی کارت‌بان با طراح در ارتباط باشید."
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        startActivity(Intent.createChooser(send, "اشتراک‌گذاری کارت‌بان"))
    }

    private fun contactForSupport() {
        val message = "سلام هادی متقی، برای همکاری یا حمایت از توسعه برنامه کارت‌بان مایل به ارتباط هستم. لطفاً اطلاعات بیشتر را ارسال کنید."
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        startActivity(Intent.createChooser(send, "ارتباط برای همکاری و حمایت"))
    }

}

data class ScanResult(val added: Int, val ignored: Int)

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ExpenseScreen(
    store: ExpenseStore, settings: SettingsStore,
    scan: (Long, Long, Map<String, String>) -> ScanResult,
    discoverSenders: () -> List<String>,
    onShareApp: () -> Unit,
    onContactSupport: () -> Unit,
    onDonation: () -> Unit,
    fontScale: Float,
    onFontScale: (Float) -> Unit,
    darkMode: Boolean,
    onToggleTheme: (Boolean) -> Unit
) {
    var expenses by remember { mutableStateOf(store.all()) }
    var categories by remember { mutableStateOf(settings.categories()) }
    var banks by remember { mutableStateOf(settings.bankMappings()) }
    var excludedSenders by remember { mutableStateOf(settings.excludedSenders()) }
    var showAdd by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var scanResult by remember { mutableStateOf<String?>(null) }
    var showReports by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var historyDate by remember {
        mutableLongStateOf(PersianCalendar().apply { timeInMillis = System.currentTimeMillis(); add(PersianCalendar.DAY_OF_MONTH, -1) }.timeInMillis)
    }
    val initialHistoryCalendar = remember { PersianCalendar().apply { timeInMillis = historyDate } }
    var historyYear by remember { mutableStateOf(initialHistoryCalendar.get(PersianCalendar.YEAR).toString()) }
    var historyMonth by remember { mutableStateOf((initialHistoryCalendar.get(PersianCalendar.MONTH) + 1).toString()) }
    var historyDay by remember { mutableStateOf(initialHistoryCalendar.get(PersianCalendar.DAY_OF_MONTH).toString()) }
    var historyDateError by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ExpenseStore.Expense?>(null) }
    var pendingEdit by remember { mutableStateOf<ExpenseStore.Expense?>(null) }
    val context = LocalContext.current
    val backupScope = rememberCoroutineScope()
    var pendingBackupRestore by remember { mutableStateOf<String?>(null) }
    val exportBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            backupScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(store.exportBackup(settings)) }
                            ?: error("امکان نوشتن فایل پشتیبان وجود ندارد.")
                    }
                }
                scanResult = result.fold({ "پشتیبان کارت‌بان با موفقیت ذخیره شد. فایل را در جای امن نگه‌دار." }, { "ذخیره پشتیبان ناموفق بود: ${it.message ?: "خطای فایل"}" })
            }
        }
    }
    val importBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            backupScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                            ?: error("امکان خواندن فایل انتخاب‌شده وجود ندارد.")
                    }
                }
                result.onSuccess { pendingBackupRestore = it }
                    .onFailure { scanResult = "خواندن فایل پشتیبان ناموفق بود: ${it.message ?: "خطای فایل"}" }
            }
        }
    }
    val today = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY,0); set(Calendar.MINUTE,0); set(Calendar.SECOND,0); set(Calendar.MILLISECOND,0) }.timeInMillis
    val tomorrow = Calendar.getInstance().apply { timeInMillis = today; add(Calendar.DAY_OF_MONTH, 1) }.timeInMillis
    val historyStart = PersianCalendar().apply {
        timeInMillis = historyDate
        set(PersianCalendar.HOUR_OF_DAY, 0); set(PersianCalendar.MINUTE, 0); set(PersianCalendar.SECOND, 0); set(PersianCalendar.MILLISECOND, 0)
    }.timeInMillis
    val historyEnd = PersianCalendar().apply { timeInMillis = historyStart; add(PersianCalendar.DAY_OF_MONTH, 1) }.timeInMillis
    val scanStart = if (selectedTab == 0) today else historyStart
    val scanEnd = if (selectedTab == 0) tomorrow else historyEnd
    fun runScan() {
        val result = scan(scanStart, scanEnd, banks)
        expenses = store.all()
        scanResult = "${result.added} هزینه جدید ثبت شد؛ ${result.ignored} پیامک نادیده گرفته شد."
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) runScan() else scanResult = "مجوز پیامک داده نشد؛ هیچ پیامی خوانده نشد."
    }
    fun setHistoryDate(value: Long) {
        historyDate = value
        val c = PersianCalendar().apply { timeInMillis = value }
        historyYear = c.get(PersianCalendar.YEAR).toString()
        historyMonth = (c.get(PersianCalendar.MONTH) + 1).toString()
        historyDay = c.get(PersianCalendar.DAY_OF_MONTH).toString()
        historyDateError = false
    }
    val visibleExpenses = if (selectedTab == 0) expenses.filter { it.occurredAt in today until tomorrow } else expenses.filter { it.occurredAt in historyStart until historyEnd }
    val total = visibleExpenses.sumOf { it.amount }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                modifier = Modifier.heightIn(min = 52.dp),
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        BrandMark(Modifier.size(34.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                            Text("کارت‌بان", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                            Text("مدیریت هزینه‌های شخصی", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                actions = {
                    IconTextAction(if (darkMode) "☀" else "☾", if (darkMode) "روشن" else "تیره") { onToggleTheme(!darkMode) }
                    TextButton(onClick = { showSettings = true }) { Text("تنظیمات") }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Primary actions stay above the list; no bottom FAB consumes list height.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = { if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) runScan() else permission.launch(Manifest.permission.READ_SMS) },
                    modifier = Modifier.weight(1.15f).height(42.dp), contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)
                ) { Text(if (selectedTab == 0) "بررسی پیامک" else "بررسی این روز", style = MaterialTheme.typography.labelMedium, maxLines = 1) }
                OutlinedButton(
                    onClick = { selectedTab = if (selectedTab == 0) 1 else 0 }, modifier = Modifier.weight(.82f).height(42.dp), contentPadding = PaddingValues(horizontal = 3.dp, vertical = 0.dp)
                ) { Text(if (selectedTab == 0) "تاریخچه" else "امروز", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                OutlinedButton(
                    onClick = { showReports = true }, modifier = Modifier.weight(.78f).height(42.dp), contentPadding = PaddingValues(horizontal = 3.dp, vertical = 0.dp)
                ) { Text("گزارشات", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                OutlinedButton(
                    onClick = { showAdd = true }, modifier = Modifier.weight(1f).height(42.dp), contentPadding = PaddingValues(horizontal = 3.dp, vertical = 0.dp)
                ) { Text("＋ افزودن", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
            }
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(if (selectedTab == 0) "مجموع هزینه‌های امروز" else "مجموع هزینه‌های ${formatPersianDate(historyStart).substringBefore(' ')}", style = MaterialTheme.typography.labelMedium)
                        Text(money(total), fontSize = 21.sp, fontWeight = FontWeight.ExtraBold)
                    }
                    Text("${visibleExpenses.size} تراکنش", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = .8f))
                }
            }
            if (selectedTab == 1) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(historyYear, { historyYear = it.filter(Char::isDigit) }, Modifier.weight(1.15f), label = { Text("سال") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, textStyle = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(historyMonth, { historyMonth = it.filter(Char::isDigit) }, Modifier.weight(.8f), label = { Text("ماه") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, textStyle = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(historyDay, { historyDay = it.filter(Char::isDigit) }, Modifier.weight(.8f), label = { Text("روز") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, textStyle = MaterialTheme.typography.bodySmall)
                    IconButton(onClick = { val d = persianDateTimestamp(historyYear, historyMonth, historyDay); if (d == null) historyDateError = true else setHistoryDate(d) }) { Text("✓", fontWeight = FontWeight.Bold) }
                }
                if (historyDateError) Text("تاریخ شمسی معتبر نیست.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { val c = PersianCalendar().apply { timeInMillis = historyStart; add(PersianCalendar.DAY_OF_MONTH, -1) }; setHistoryDate(c.timeInMillis) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("روز قبل") }
                    TextButton(onClick = { val c = PersianCalendar().apply { timeInMillis = historyStart; add(PersianCalendar.DAY_OF_MONTH, 1) }; setHistoryDate(c.timeInMillis) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("روز بعد") }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (selectedTab == 0) "هزینه‌های امروز" else "هزینه‌های روز انتخاب‌شده", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.weight(1f))
                if (selectedTab == 1) TextButton(onClick = { showReports = true }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("گزارشات و نمودارها") }
            }
            if (visibleExpenses.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("هزینه‌ای برای این روز ثبت نشده است.", color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 8.dp)) {
                    items(visibleExpenses, key = { it.id }) { e ->
                        Card(
                            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                        ) {
                            Row(Modifier.padding(horizontal = 11.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(e.bankName.ifBlank { e.sender.ifBlank { e.note } }, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                    if (e.note.isNotBlank() && (e.bankName.isNotBlank() || e.sender.isNotBlank())) Text(e.note, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                    Text("${e.category} • ${formatPersianDate(e.occurredAt)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(money(e.amount), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                                    Row {
                                        TextButton(onClick = { pendingEdit = e }, contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)) { Text("ویرایش", style = MaterialTheme.typography.labelSmall) }
                                        TextButton(onClick = { pendingDelete = e }, contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)) { Text("حذف", style = MaterialTheme.typography.labelSmall) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (showAdd) AddExpenseDialog(categories = categories, allowDate = selectedTab == 1, initialDate = historyDate, onDismiss = { showAdd = false }) { amount, category, note, at ->
        store.insert(amount, category, note, at); expenses = store.all(); showAdd = false
    }
    pendingEdit?.let { e -> EditExpenseDialog(expense = e, categories = categories, onDismiss = { pendingEdit = null }) { amount, category, note ->
        store.update(e.id, amount, category, note); expenses = store.all(); pendingEdit = null
    } }
    pendingDelete?.let { e -> AlertDialog(onDismissRequest = { pendingDelete = null }, title = { Text("حذف هزینه؟") }, confirmButton = { TextButton(onClick = { store.delete(e.id); expenses = store.all(); pendingDelete = null }) { Text("حذف") } }, dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("انصراف") } }) }
    if (showReports) ReportsDialog(expenses = expenses, onDismiss = { showReports = false })
    if (showSettings) SettingsDialog(
        categories = categories, banks = banks, excludedSenders = excludedSenders, discoverSenders = discoverSenders,
        onShareApp = onShareApp,
        onContactSupport = onContactSupport,
        fontScale = fontScale, onFontScale = onFontScale, onDonation = onDonation,
        onExportBackup = { exportBackupLauncher.launch("kartban-backup.json") },
        onImportBackup = { importBackupLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
        onAddCategory = { settings.addCategory(it); categories = settings.categories() },
        onRemoveCategory = { settings.removeCategory(it); categories = settings.categories() },
        onSaveBank = { sender, name -> settings.saveBank(sender, name); banks = settings.bankMappings() },
        onRemoveBank = { settings.removeBank(it); banks = settings.bankMappings() },
        onSetExcluded = { sender, excluded -> settings.setSenderExcluded(sender, excluded); excludedSenders = settings.excludedSenders() },
        onDismiss = { showSettings = false }
    )
    pendingBackupRestore?.let { raw ->
        AlertDialog(
            onDismissRequest = { pendingBackupRestore = null },
            title = { Text("بازیابی پشتیبان؟") },
            text = { Text("با تأیید، فهرست هزینه‌ها و تنظیمات فعلی با اطلاعات داخل فایل پشتیبان جایگزین می‌شود. قبل از ادامه، از وضعیت فعلی هم پشتیبان بگیرید.") },
            confirmButton = {
                TextButton(onClick = {
                    val result = runCatching { store.importBackup(raw, settings) }
                    result.onSuccess { count ->
                        expenses = store.all(); categories = settings.categories(); banks = settings.bankMappings()
                        excludedSenders = settings.excludedSenders(); onToggleTheme(settings.isDarkTheme())
                        scanResult = "بازیابی انجام شد؛ $count هزینه و تنظیمات پشتیبان بازیابی شد."
                    }.onFailure { scanResult = "بازیابی انجام نشد: ${it.message ?: "فایل نامعتبر است"}" }
                    pendingBackupRestore = null
                }) { Text("بازیابی و جایگزینی") }
            },
            dismissButton = { TextButton(onClick = { pendingBackupRestore = null }) { Text("انصراف") } }
        )
    }
    scanResult?.let { msg -> AlertDialog(onDismissRequest = { scanResult = null }, confirmButton = { TextButton(onClick = { scanResult = null }) { Text("باشه") } }, text = { Text(msg) }) }
}

private data class MonthReportPoint(val label: String, val total: Long, val count: Int)

@Composable private fun ReportsDialog(expenses: List<ExpenseStore.Expense>, onDismiss: () -> Unit) {
    val now = remember { System.currentTimeMillis() }
    var selectedMonthOffset by remember { mutableIntStateOf(0) }
    val selectedMonthCalendar = remember(selectedMonthOffset) { PersianCalendar().apply { timeInMillis = now; set(PersianCalendar.DAY_OF_MONTH, 1); add(PersianCalendar.MONTH, -selectedMonthOffset) } }
    val monthNames = listOf("فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور", "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند")
    val monthPoints = remember(expenses, now) {
        (5 downTo 0).map { offset ->
            val start = PersianCalendar().apply {
                timeInMillis = now
                set(PersianCalendar.DAY_OF_MONTH, 1)
                set(PersianCalendar.HOUR_OF_DAY, 0); set(PersianCalendar.MINUTE, 0)
                set(PersianCalendar.SECOND, 0); set(PersianCalendar.MILLISECOND, 0)
                add(PersianCalendar.MONTH, -offset)
            }
            val end = PersianCalendar().apply { timeInMillis = start.timeInMillis; add(PersianCalendar.MONTH, 1) }
            val items = expenses.filter { it.occurredAt >= start.timeInMillis && it.occurredAt < end.timeInMillis }
            MonthReportPoint(monthNames[start.get(PersianCalendar.MONTH)], items.sumOf { it.amount }, items.size)
        }
    }
    val currentMonthStart = selectedMonthCalendar.timeInMillis
    val selectedMonthEnd = PersianCalendar().apply { timeInMillis = currentMonthStart; add(PersianCalendar.MONTH, 1) }.timeInMillis
    val currentMonthItems = expenses.filter { it.occurredAt >= currentMonthStart && it.occurredAt < selectedMonthEnd }
    val monthTotal = currentMonthItems.sumOf { it.amount }
    val categoryTotals = currentMonthItems.groupBy { it.category }
        .mapValues { (_, rows) -> rows.sumOf { it.amount } }
        .entries.sortedByDescending { it.value }
    val maxMonth = (monthPoints.maxOfOrNull { it.total } ?: 0L).coerceAtLeast(1L)
    val dayOfMonth = PersianCalendar().apply { timeInMillis = now }.get(PersianCalendar.DAY_OF_MONTH).coerceAtLeast(1)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("گزارشات و نمودارهای کارت‌بان", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 590.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { selectedMonthOffset = (selectedMonthOffset + 1).coerceAtMost(120) }) { Text("ماه قبل") }
                    Text("${monthNames[selectedMonthCalendar.get(PersianCalendar.MONTH)]} ${selectedMonthCalendar.get(PersianCalendar.YEAR)}", fontWeight = FontWeight.Bold)
                    TextButton(onClick = { selectedMonthOffset = (selectedMonthOffset - 1).coerceAtLeast(0) }, enabled = selectedMonthOffset > 0) { Text("ماه بعد") }
                }
                Text("گزارش ماه انتخاب‌شده · تمام مبالغ به ریال", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Card(Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("مجموع هزینه", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            Text(money(monthTotal), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                    Card(Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("تعداد تراکنش", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                            Text("${currentMonthItems.size}", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("روند هزینه در ۶ ماه اخیر", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Row(
                            Modifier.fillMaxWidth().height(150.dp),
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalAlignment = Alignment.Bottom
                        ) {
                            monthPoints.forEach { point ->
                                Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Bottom) {
                                    Text(if (point.total > 0) compactMoney(point.total) else "—", style = MaterialTheme.typography.labelSmall, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.BottomCenter) {
                                        val barHeight = if (point.total == 0L) 3.dp else (108f * (point.total.toFloat() / maxMonth.toFloat())).coerceAtLeast(7f).dp
                                        Box(Modifier.width(22.dp).height(barHeight).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)))
                                    }
                                    Text(point.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                    Text("${point.count}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        Text("عدد زیر هر ستون: تعداد تراکنش‌های آن ماه", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Text("سهم دسته‌بندی‌ها در ماه انتخاب‌شده", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        if (categoryTotals.isEmpty()) {
                            Text("برای این ماه هنوز هزینه‌ای ثبت نشده است.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            categoryTotals.forEach { (category, value) ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(category, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                        val sharePercent = if (monthTotal == 0L) 0 else ((value.toDouble() / monthTotal.toDouble()) * 100.0).toInt()
                                        Text("${compactMoney(value)} · ${sharePercent}٪", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                                    }
                                    Box(Modifier.fillMaxWidth().height(9.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))) {
                                        Box(Modifier.fillMaxWidth((value.toDouble() / monthTotal.coerceAtLeast(1L).toDouble()).toFloat().coerceIn(0f, 1f)).fillMaxHeight().background(MaterialTheme.colorScheme.secondary, RoundedCornerShape(8.dp)))
                                    }
                                }
                            }
                        }
                    }
                }
                val average = if (currentMonthItems.isEmpty()) 0L else monthTotal / currentMonthItems.size
                Text("میانگین هر تراکنش: ${money(average)} ریال", style = MaterialTheme.typography.bodySmall)
                Text("میانگین هزینه روزانه: ${money(monthTotal / (if (selectedMonthOffset == 0) dayOfMonth else selectedMonthCalendar.getActualMaximum(PersianCalendar.DAY_OF_MONTH)))} ریال", style = MaterialTheme.typography.bodySmall)
                Text("گزارش‌ها از هزینه‌های ذخیره‌شده در همین دستگاه محاسبه می‌شوند.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("بستن") } }
    )
}

@Composable private fun BrandMark(modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(id = ir.roozhesab.app.R.drawable.ic_cardban_logo),
        contentDescription = "نشان کارت‌بان",
        modifier = modifier
    )
}

@Composable private fun IconTextAction(symbol: String, label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 5.dp)) {
        Text("$symbol $label", style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun AddExpenseDialog(categories: List<String>, allowDate: Boolean, initialDate: Long, onDismiss: () -> Unit, onSave: (Long, String, String, Long) -> Unit) {
    var amount by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(categories.firstOrNull() ?: "سایر") }
    var categoryExpanded by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    val nowPersian = remember(initialDate) { PersianCalendar().apply { timeInMillis = initialDate } }
    var year by remember { mutableStateOf(nowPersian.get(PersianCalendar.YEAR).toString()) }
    var month by remember { mutableStateOf((nowPersian.get(PersianCalendar.MONTH) + 1).toString()) }
    var day by remember { mutableStateOf(nowPersian.get(PersianCalendar.DAY_OF_MONTH).toString()) }
    var dateError by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (allowDate) "ثبت هزینه در روز دیگر" else "ثبت هزینه") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(amount, { amount = groupedInput(it) }, label = { Text("مبلغ (ریال)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            ExposedDropdownMenuBox(expanded = categoryExpanded, onExpandedChange = { categoryExpanded = !categoryExpanded }) {
                OutlinedTextField(value = category, onValueChange = {}, readOnly = true, label = { Text("دسته‌بندی") }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = categoryExpanded) }, modifier = Modifier.menuAnchor().fillMaxWidth())
                ExposedDropdownMenu(expanded = categoryExpanded, onDismissRequest = { categoryExpanded = false }) { categories.forEach { item -> DropdownMenuItem(text = { Text(item) }, onClick = { category = item; categoryExpanded = false }) } }
            }
            OutlinedTextField(note, { note = it }, label = { Text("شرح") }, singleLine = true)
            if (allowDate) {
                Text("تاریخ شمسی")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(year, { year = it.filter(Char::isDigit) }, Modifier.weight(1.3f), label = { Text("سال") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                    OutlinedTextField(month, { month = it.filter(Char::isDigit) }, Modifier.weight(1f), label = { Text("ماه") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                    OutlinedTextField(day, { day = it.filter(Char::isDigit) }, Modifier.weight(1f), label = { Text("روز") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                }
                if (dateError) Text("تاریخ شمسی معتبر نیست.", color = MaterialTheme.colorScheme.error)
            }
        }
    }, confirmButton = {
        TextButton(enabled = amountDigits(amount).toLongOrNull()?.let { it > 0 } == true, onClick = {
            val at = if (allowDate) persianDateTimestamp(year, month, day) else System.currentTimeMillis()
            if (at == null) dateError = true else onSave(amountDigits(amount).toLong(), category, note.ifBlank { "هزینه دستی" }, at)
        }) { Text("ثبت") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("انصراف") } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun EditExpenseDialog(expense: ExpenseStore.Expense, categories: List<String>, onDismiss: () -> Unit, onSave: (Long, String, String) -> Unit) {
    var amount by remember(expense.id) { mutableStateOf(groupedInput(expense.amount.toString())) }
    var category by remember(expense.id) { mutableStateOf(if (expense.category == "نیازمند دسته‌بندی") "" else expense.category) }
    var expanded by remember(expense.id) { mutableStateOf(false) }
    var note by remember(expense.id) { mutableStateOf(expense.note) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (expense.category == "نیازمند دسته‌بندی") "انتخاب دسته‌بندی هزینه" else "ویرایش هزینه") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(amount, { amount = groupedInput(it) }, label = { Text("مبلغ (ریال)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = !expanded }) {
                OutlinedTextField(value = category.ifBlank { "انتخاب دسته‌بندی" }, onValueChange = {}, readOnly = true, label = { Text("دسته‌بندی") }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) }, modifier = Modifier.menuAnchor().fillMaxWidth())
                ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) { categories.forEach { item -> DropdownMenuItem(text = { Text(item) }, onClick = { category = item; expanded = false }) } }
            }
            OutlinedTextField(note, { note = it }, label = { Text("شرح") }, singleLine = true)
        }
    }, confirmButton = { TextButton(enabled = amountDigits(amount).toLongOrNull()?.let { it > 0 } == true && category.isNotBlank(), onClick = { onSave(amountDigits(amount).toLong(), category, note.ifBlank { "هزینه بانکی" }) }) { Text("ذخیره") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("انصراف") } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun SettingsDialog(
    categories: List<String>, banks: Map<String, String>, excludedSenders: Set<String>, discoverSenders: () -> List<String>,
    onShareApp: () -> Unit,
    onContactSupport: () -> Unit,
    onDonation: () -> Unit, fontScale: Float, onFontScale: (Float) -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onAddCategory: (String) -> Unit, onRemoveCategory: (String) -> Unit,
    onSaveBank: (String, String) -> Unit, onRemoveBank: (String) -> Unit, onSetExcluded: (String, Boolean) -> Unit, onDismiss: () -> Unit
) {
    var tab by remember { mutableIntStateOf(0) }
    var newCategory by remember { mutableStateOf("") }
    var senders by remember { mutableStateOf(emptyList<String>()) }
    var selectedSender by remember { mutableStateOf("") }
    var bankName by remember { mutableStateOf("") }
    var senderExpanded by remember { mutableStateOf(false) }
    var manualExcludedSender by remember { mutableStateOf("") }
    var loadingSenders by remember { mutableStateOf(false) }
    var senderLoadError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun refreshSenders() {
        if (loadingSenders) return
        loadingSenders = true
        senderLoadError = null
        scope.launch {
            try {
                val found = withContext(Dispatchers.IO) { discoverSenders().distinct().sorted() }
                senders = found
                if (selectedSender.isBlank()) selectedSender = found.firstOrNull().orEmpty()
            } catch (_: Exception) {
                senderLoadError = "خواندن پیامک‌ها ناموفق بود؛ مجوز پیامک و فضای خالی دستگاه را بررسی کنید."
            } finally {
                loadingSenders = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("تنظیمات کارت‌بان") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(min = 300.dp, max = 540.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                TabRow(selectedTabIndex = tab) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("دسته‌ها", fontSize = 11.sp, maxLines = 1) })
                    Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("بانکی", fontSize = 11.sp, maxLines = 1) })
                    Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("غیربانکی", fontSize = 11.sp, maxLines = 1) })
                    Tab(selected = tab == 3, onClick = { tab = 3 }, text = { Text("درباره", fontSize = 11.sp, maxLines = 1) })
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    when (tab) {
                        0 -> {
                            Text("دسته‌بندی هزینه‌ها", fontWeight = FontWeight.Bold)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(newCategory, { newCategory = it }, Modifier.weight(1f), label = { Text("دسته جدید") }, singleLine = true)
                                TextButton(onClick = { onAddCategory(newCategory); newCategory = "" }, enabled = newCategory.isNotBlank()) { Text("افزودن") }
                            }
                            categories.forEach { cat -> Row(verticalAlignment = Alignment.CenterVertically) { Text(cat, Modifier.weight(1f)); TextButton(onClick = { onRemoveCategory(cat) }) { Text("حذف") } } }
                        }
                        1 -> {
                            Text("سرشماره‌های بانکی", fontWeight = FontWeight.Bold)
                            Text("فقط سرشماره‌های دارای پیامک تراکنشی از ابتدای سال جاری شمسی بررسی می‌شوند؛ حداکثر ۵۰۰۰ پیامک و ۱۰۰ سرشماره برای جلوگیری از کندی گوشی.", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = { refreshSenders() }, enabled = !loadingSenders, modifier = Modifier.fillMaxWidth()) { Text(if (loadingSenders) "در حال بررسی پیامک‌های سال جاری…" else "بارگذاری سرشماره‌های تراکنشی") }
                            senderLoadError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            Text(if (senders.isEmpty()) "هنوز سرشماره تراکنشی پیدا نشده است؛ مجوز پیامک و وجود پیامک برداشت را بررسی کنید." else "${senders.size} سرشماره دارای تراکنش پیدا شد.", style = MaterialTheme.typography.bodySmall)
                            OutlinedTextField(selectedSender, { selectedSender = it }, label = { Text("سرشماره (قابل ورود دستی)") }, singleLine = true)
                            if (senders.isNotEmpty()) {
                                ExposedDropdownMenuBox(expanded = senderExpanded, onExpandedChange = { senderExpanded = !senderExpanded }) {
                                    OutlinedTextField(value = "انتخاب سرشماره کشف‌شده", onValueChange = {}, readOnly = true, label = { Text("فهرست تراکنشی‌ها") }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(senderExpanded) }, modifier = Modifier.menuAnchor().fillMaxWidth())
                                    ExposedDropdownMenu(expanded = senderExpanded, onDismissRequest = { senderExpanded = false }) { senders.forEach { item -> DropdownMenuItem(text = { Text(item) }, onClick = { selectedSender = item; senderExpanded = false }) } }
                                }
                            }
                            OutlinedTextField(bankName, { bankName = it }, label = { Text("نام بانک یا مؤسسه") }, singleLine = true)
                            Button(onClick = { onSaveBank(selectedSender, bankName); bankName = "" }, enabled = selectedSender.isNotBlank() && bankName.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("ذخیره سرشماره بانکی") }
                            banks.forEach { (sender, name) -> Row(verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text(name); Text(sender, style = MaterialTheme.typography.bodySmall) }; TextButton(onClick = { onRemoveBank(sender) }) { Text("حذف") } } }
                        }
                        2 -> {
                            Text("سرشماره‌های غیر بانکی", fontWeight = FontWeight.Bold)
                            Text("فهرست کشف‌شده فقط تراکنش‌های سال جاری شمسی را در بر می‌گیرد. میلی، کیف‌پول‌ها و فرستنده‌های اطلاع‌رسانی را اینجا علامت بزنید تا پیامک‌هایشان در اسکن هزینه نادیده گرفته شود.", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = { refreshSenders() }, enabled = !loadingSenders, modifier = Modifier.fillMaxWidth()) { Text(if (loadingSenders) "در حال بررسی…" else "به‌روزرسانی فهرست تراکنش‌های سال جاری") }
                            OutlinedTextField(manualExcludedSender, { manualExcludedSender = it }, label = { Text("افزودن دستی سرشماره") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            Button(onClick = { onSetExcluded(manualExcludedSender.trim(), true); manualExcludedSender = "" }, enabled = manualExcludedSender.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("افزودن به غیربانکی‌ها") }
                            val knownSenders = (senders + banks.keys + excludedSenders).distinct().sorted()
                            if (knownSenders.isEmpty()) Text("فهرست خالی است؛ سرشماره را دستی اضافه کنید یا فهرست تراکنشی‌ها را بارگذاری کنید.", style = MaterialTheme.typography.bodySmall)
                            knownSenders.forEach { sender ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(sender, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                    Checkbox(checked = excludedSenders.any { it == sender }, onCheckedChange = { onSetExcluded(sender, it) })
                                    Text("غیربانکی", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            Text("این انتخاب از اسکن بعدی اعمال می‌شود و هزینه‌های قبلی را خودکار حذف نمی‌کند.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        else -> {
                            Text("کارت‌بان", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text("مدیریت هزینه‌های شخصی با تمرکز بر پیامک‌های تراکنشی بانک‌ها.", style = MaterialTheme.typography.bodyMedium)
                            HorizontalDivider()
                            Text("طراح و توسعه‌دهنده", fontWeight = FontWeight.SemiBold)
                            Text("هادی متقی")
                            Text("شناسه بله: mottaghi1355@", style = MaterialTheme.typography.bodyMedium)
                            Text("توجه: هزینه‌ها فعلاً فقط روی همین دستگاه ذخیره می‌شوند. حذف برنامه یا پاک‌کردن داده‌های آن، اطلاعات را پاک می‌کند؛ برای به‌روزرسانی برنامه را حذف نکنید.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            Button(onClick = onShareApp, modifier = Modifier.fillMaxWidth()) { Text("اشتراک‌گذاری کارت‌بان") }
                            OutlinedButton(onClick = onExportBackup, modifier = Modifier.fillMaxWidth()) { Text("تهیه فایل پشتیبان") }
                            OutlinedButton(onClick = onImportBackup, modifier = Modifier.fillMaxWidth()) { Text("بازیابی از فایل پشتیبان") }
                            Button(onClick = onDonation, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B), contentColor = Color.White)) { Text("☕  برای من یک قهوه بخر") }
                            Text("اگر کارت‌بان برای شما مفید بوده است، می‌توانید در صورت تمایل با هر مبلغی از آن حمایت کنید. این حمایت کاملاً اختیاری است و استفاده از تمام امکانات برنامه رایگان خواهد ماند. از همراهی شما سپاسگزاریم.", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = onContactSupport, modifier = Modifier.fillMaxWidth()) { Text("ارتباط با طراح") }
                            Text("اندازه نوشته‌ها", fontWeight = FontWeight.SemiBold)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0.85f to "کوچک", 1.0f to "معمولی", 1.15f to "بزرگ", 1.3f to "خیلی بزرگ").forEach { (scale, label) ->
                                    FilterChip(selected = kotlin.math.abs(fontScale - scale) < 0.01f, onClick = { onFontScale(scale) }, label = { Text(label, fontSize = 10.sp) })
                                }
                            }
                            Text("پشتیبان شامل هزینه‌ها و تنظیمات است و به‌صورت فایل JSON روی محل انتخابی شما ذخیره می‌شود. فایل پشتیبان خوانا و حاوی اطلاعات مالی شخصی است؛ آن را فقط در محل امن نگه دارید. بازیابی، اطلاعات فعلی را جایگزین می‌کند.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("حمایت مالی کاملاً اختیاری است و هیچ قابلیت پولی یا اشتراک اجباری در کارت‌بان وجود ندارد.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("بستن") } }
    )
}

private fun amountDigits(value: String): String = SmsExpenseParser.normalizeDigits(value).filter { it in '0'..'9' }
private fun groupedInput(value: String): String {
    val digits = amountDigits(value).trimStart('0').ifEmpty { if (amountDigits(value).isNotEmpty()) "0" else "" }
    return digits.reversed().chunked(3).joinToString(",").reversed()
}
private fun money(v: Long) = String.format(Locale("fa"), "%,d", v)
private fun compactMoney(v: Long): String = when {
    v >= 1_000_000_000L -> String.format(Locale("fa"), "%.1fب", v / 1_000_000_000.0)
    v >= 1_000_000L -> String.format(Locale("fa"), "%.1fم", v / 1_000_000.0)
    v >= 1_000L -> String.format(Locale("fa"), "%.0fه", v / 1_000.0)
    else -> money(v)
}

private fun persianDateTimestamp(yearText: String, monthText: String, dayText: String): Long? {
    val y = SmsExpenseParser.normalizeDigits(yearText).toIntOrNull() ?: return null
    val m = SmsExpenseParser.normalizeDigits(monthText).toIntOrNull() ?: return null
    val d = SmsExpenseParser.normalizeDigits(dayText).toIntOrNull() ?: return null
    if (m !in 1..12 || d !in 1..31 || y !in 1300..1500) return null
    val cal = PersianCalendar().apply { clear(); set(PersianCalendar.YEAR, y); set(PersianCalendar.MONTH, m - 1); set(PersianCalendar.DAY_OF_MONTH, d); set(PersianCalendar.HOUR_OF_DAY, 12) }
    if (cal.get(PersianCalendar.YEAR) != y || cal.get(PersianCalendar.MONTH) != m - 1 || cal.get(PersianCalendar.DAY_OF_MONTH) != d) return null
    return cal.timeInMillis
}

private fun SmsExpenseParser.PersianDateParts.toTimestamp(fallbackTimestamp: Long): Long {
    // SmsExpenseParser has already resolved missing year/month using the SMS receipt timestamp.
    // Keep this fallback only for compatibility with any older Candidate values.
    val resolvedYear = year ?: PersianCalendar().apply { timeInMillis = fallbackTimestamp }.get(PersianCalendar.YEAR)
    return PersianCalendar().apply { clear(); set(PersianCalendar.YEAR, resolvedYear); set(PersianCalendar.MONTH, month - 1); set(PersianCalendar.DAY_OF_MONTH, day); set(PersianCalendar.HOUR_OF_DAY, hour); set(PersianCalendar.MINUTE, minute); set(PersianCalendar.SECOND, second); set(PersianCalendar.MILLISECOND, 0) }.timeInMillis
}

private fun formatPersianDate(timestamp: Long): String {
    val c = PersianCalendar().apply { timeInMillis = timestamp }
    return String.format(Locale("fa"), "%04d/%02d/%02d %02d:%02d", c.get(PersianCalendar.YEAR), c.get(PersianCalendar.MONTH) + 1, c.get(PersianCalendar.DAY_OF_MONTH), c.get(PersianCalendar.HOUR_OF_DAY), c.get(PersianCalendar.MINUTE))
}

private fun persianMonthStartMillis(): Long = PersianCalendar().apply { set(PersianCalendar.DAY_OF_MONTH, 1); set(PersianCalendar.HOUR_OF_DAY, 0); set(PersianCalendar.MINUTE, 0); set(PersianCalendar.SECOND, 0); set(PersianCalendar.MILLISECOND, 0) }.timeInMillis
