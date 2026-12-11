// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.ui.main

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.openminis.leavehome.R
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.openminis.leavehome.data.*
import com.openminis.leavehome.monitor.MonitorForegroundService
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.util.UUID

private val weekdayLabels = listOf("一", "二", "三", "四", "五", "六", "日")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
  val context = LocalContext.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val store = remember { TaskStore(context) }
  val homeStore = remember { HomeProfileStore(context) }
  val occurrences = remember { OccurrenceStore(context) }
  var tasks by remember { mutableStateOf(emptyList<ReminderTask>()) }
  var dataError by remember { mutableStateOf<String?>(null) }
  var homeSet by remember { mutableStateOf(false) }
  var items by remember { mutableStateOf(emptyList<ReminderOccurrence>()) }
  var problems by remember { mutableStateOf(emptyList<String>()) }
  var editor by remember { mutableStateOf<ReminderTask?>(null) }
  var creating by remember { mutableStateOf(false) }
  var deleting by remember { mutableStateOf<ReminderTask?>(null) }
  var setupDialog by remember { mutableStateOf(false) }
  var message by remember { mutableStateOf<String?>(null) }
  var capturing by remember { mutableStateOf(false) }
  var captureGeneration by remember { mutableIntStateOf(0) }
  val status by MonitorForegroundService.status.collectAsState()
  val running by MonitorForegroundService.serviceRunning.collectAsState()
  val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
    MonitorForegroundService.reconcile(context)
    problems = MonitoringAccess.problems(context)
  }

  fun refresh() {
    runCatching {
      tasks = store.load()
      homeSet = homeStore.load() != null
      items = occurrences.activeItems(tasks, LocalDateTime.now())
      dataError = null
    }.onFailure { dataError = it.message ?: "无法读取本机数据，请勿清除或覆盖数据。" }
    problems = MonitoringAccess.problems(context)
  }
  fun save(next: List<ReminderTask>): Boolean = runCatching {
    check(dataError == null) { "事项数据异常，暂不可覆盖保存。" }
    store.save(next)
    check(occurrences.reconcileCurrent(next)) { "事项已保存，但本轮状态未更新，请重试。" }
    tasks = next
    MonitorForegroundService.reconcile(context)
    refresh()
    true
  }.getOrElse { message = it.message ?: "保存失败，请重试。"; false }

  DisposableEffect(lifecycle) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        refresh()
        MonitorForegroundService.reconcile(context)
      }
    }
    lifecycle.addObserver(observer)
    onDispose {
      lifecycle.removeObserver(observer)
      captureGeneration++
      capturing = false
    }
  }
  LaunchedEffect(lifecycle) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
      refresh()
      MonitorForegroundService.reconcile(context)
      while (true) { delay(3_000); refresh() }
    }
  }
  LaunchedEffect(captureGeneration, capturing) {
    if (capturing) {
      delay(35_000)
      capturing = false
      captureGeneration++
      message = "未能及时取得有效位置或家庭网络。请在家连好 Wi-Fi、开启定位后重试。"
    }
  }

  fun captureHome() {
    if (!LocationSupport.hasFine(context) || !LocationSupport.enabled(context)) {
      message = "请先允许精确位置并开启系统定位，然后在家连接 Wi-Fi。"
      return
    }
    capturing = true
    val generation = ++captureGeneration
    WifiSnapshot.captureCurrent(context) { bssid ->
      if (generation != captureGeneration) return@captureCurrent
      if (bssid == null) {
        capturing = false
        message = "无法读取当前 Wi-Fi 的标识。请确认已连接家庭 Wi-Fi，并允许精确位置。"
      } else LocationSupport.current(context, ContextCompat.getMainExecutor(context)) { location ->
        if (generation == captureGeneration) {
          if (location == null || !location.hasAccuracy() || location.accuracy <= 0f || location.accuracy > 100f ||
            !location.latitude.isFinite() || !location.longitude.isFinite() || !LocationSupport.isFresh(location)) {
            capturing = false
            message = "定位暂不够准确，未保存家庭设置。请稍后在家重试。"
          } else WifiSnapshot.captureCurrent(context) { verifiedBssid ->
            if (generation == captureGeneration) {
              capturing = false
              if (verifiedBssid != bssid || WifiSnapshot.isRadioOn(context) != true) {
                message = "记录过程中家庭 Wi-Fi 已改变，未保存。请重新在家连接后记录。"
              } else runCatching {
                homeStore.save(HomeProfile(bssid, location.latitude, location.longitude))
                occurrences.closeRound()
                MonitorForegroundService.refresh(context)
                refresh()
                message = "家庭网络与位置已同时记录。权限就绪、有启用事项后，在家稳定两分钟才会武装。"
              }.onFailure { message = it.message ?: "家庭设置未能保存。" }
            }
          }
        }
      }
    }
  }

  Scaffold(
    topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
    floatingActionButton = {
      FloatingActionButton(onClick = { creating = true }, modifier = Modifier) { Text("＋") }
    },
  ) { padding ->
    LazyColumn(
      modifier = Modifier.padding(padding).padding(horizontal = 16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item {
        Card(Modifier.fillMaxWidth()) {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("自动提醒", style = MaterialTheme.typography.titleMedium)
            Text(when {
              dataError != null -> "本机数据读取失败 · 自动提醒不可用"
              tasks.none { it.enabled } -> "没有启用事项 · 监测已停止"
              problems.isNotEmpty() -> "自动提醒不可用"
              !homeSet -> "尚未设置家庭网络"
              !running -> "监测尚未运行，请检查系统后台限制"
              else -> status
            }, color = if (problems.isNotEmpty() || dataError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            dataError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            problems.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
            Text(if (homeSet) "家庭网络与位置已记录 · 单个接入点" else "请在家连接家庭 Wi-Fi 后录入网络与位置。", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { setupDialog = true }, enabled = !capturing) {
              Text(if (capturing) "正在记录…" else if (homeSet) "重新记录家庭网络" else "设置家庭网络")
            }
            if (!LocationSupport.hasFine(context)) {
              OutlinedButton(onClick = { permissionRequest.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) }) { Text("允许精确位置") }
            }
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
              OutlinedButton(onClick = { permissionRequest.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }) { Text("允许通知") }
            }
            if (!LocationSupport.hasBackground(context)) {
              OutlinedButton(onClick = {
                if (Build.VERSION.SDK_INT == 29) permissionRequest.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                else {
                  message = "请在应用权限中将位置信息设为“始终允许”，并保留精确位置。返回后会重新检查。"
                  context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                }
              }) { Text("允许后台位置") }
            }
            TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) { Text("系统定位设置") }
            TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }) { Text("权限与电池设置") }
            Text("请在系统设置允许后台运行，并关闭对本 App 的电池限制。被强行停止后需重新打开。Wi-Fi 与定位受系统限制，可能延迟或漏提醒。", style = MaterialTheme.typography.bodySmall)
          }
        }
      }
      if (items.isNotEmpty()) {
        item {
          Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
              Text("本轮离家清单", style = MaterialTheme.typography.titleMedium)
              items.forEach { occurrence ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                  Column(Modifier.weight(1f)) {
                    Text(occurrence.title)
                    Text("${occurrence.start}–${occurrence.end}", style = MaterialTheme.typography.bodySmall)
                  }
                  TextButton(enabled = !occurrence.completed, onClick = {
                    if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
                      message = "请先解锁手机再处理事项。"
                    } else runCatching {
                      check(occurrences.complete(occurrence.key, LocalDateTime.now())) { "本事项已过期或无法保存。" }
                      MonitorForegroundService.refresh(context)
                      refresh()
                    }.onFailure { message = it.message ?: "未能完成事项。" }
                  }) { Text(if (occurrence.completed) "已完成" else "完成") }
                }
              }
              TextButton(onClick = { MonitorForegroundService.ignore(context); refresh() }) { Text("忽略本次") }
              Text("完成后本窗口当天锁定；忽略仅停止本轮提醒。", style = MaterialTheme.typography.bodySmall)
            }
          }
        }
      }
      item {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text("我的事项", style = MaterialTheme.typography.titleLarge)
          Spacer(Modifier.weight(1f))
          Text("${tasks.count { it.enabled }} 启用")
        }
      }
      if (tasks.isEmpty()) {
        item { Text("还没有事项。点击右下角添加，例如“带饭”。", modifier = Modifier.padding(vertical = 16.dp)) }
      }
      items(tasks, key = { it.id }) { task ->
        TaskCard(task,
          onToggle = { enabled -> save(tasks.map { if (it.id == task.id) it.copy(enabled = enabled) else it }) },
          onEdit = { editor = task },
          onDelete = { deleting = task },
        )
      }
      item { Text("资料仅保存在本机，无账号、云同步或导出；定位与围栏由 Google Play 服务提供。卸载或清除数据后无法恢复。", style = MaterialTheme.typography.bodySmall) }
      item { Spacer(Modifier.height(90.dp)) }
    }
  }

  if (creating || editor != null) {
    TaskEditorDialog(editor, onDismiss = { creating = false; editor = null }, onSave = { task ->
      val next = if (editor == null) tasks + task else tasks.map { if (it.id == editor!!.id) task else it }
      if (save(next)) { creating = false; editor = null }
    })
  }
  deleting?.let { task ->
    AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除事项？") },
      text = { Text("删除后将停止这项提醒，无法撤销。") },
      confirmButton = { TextButton(onClick = { if (save(tasks.filterNot { it.id == task.id })) deleting = null }) { Text("删除") } },
      dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } })
  }
  if (setupDialog) {
    AlertDialog(onDismissRequest = { setupDialog = false }, title = { Text(if (homeSet) "重新记录家庭网络" else "记录家庭网络") },
      text = { Text("请确认你此刻在家，手机已连接家庭 Wi-Fi。将同时记录当前接入点和家位置；旧轮次会结束。单个 BSSID 绑定不覆盖双频切换或其他 Mesh 节点。位置由系统提供；本 App 不发起网络请求、不上传或备份配置。定位与地理围栏由 Google Play 服务提供，其数据处理受系统设置和 Google 条款约束。") },
      confirmButton = { TextButton(onClick = { setupDialog = false; captureHome() }) { Text("我在家，开始记录") } },
      dismissButton = { TextButton(onClick = { setupDialog = false }) { Text("取消") } })
  }
  message?.let { text ->
    AlertDialog(onDismissRequest = { message = null }, title = { Text(stringResource(R.string.app_name)) }, text = { Text(text) },
      confirmButton = { TextButton(onClick = { message = null }) { Text("知道了") } })
  }
}

@Composable
private fun TaskCard(task: ReminderTask, onToggle: (Boolean) -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
  Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          Text(task.title, style = MaterialTheme.typography.titleMedium)
          Text(task.weekdays.sorted().mapNotNull { weekdayLabels.getOrNull(it - 1) }.joinToString("  "), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = task.enabled, onCheckedChange = onToggle)
      }
      task.windows.forEach { Text("${it.start}–${it.end}", style = MaterialTheme.typography.bodyMedium) }
      Text("结束前均可随离家提醒，建议开始时间不限制触发。", style = MaterialTheme.typography.bodySmall)
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onEdit) { Text("编辑") }
        TextButton(onClick = onDelete) { Text("删除") }
      }
    }
  }
}

@Composable
private fun TaskEditorDialog(initial: ReminderTask?, onDismiss: () -> Unit, onSave: (ReminderTask) -> Unit) {
  var title by remember(initial?.id) { mutableStateOf(initial?.title.orEmpty()) }
  var weekdays by remember(initial?.id) { mutableStateOf(initial?.weekdays ?: (1..7).toSet()) }
  var windows by remember(initial?.id) { mutableStateOf(initial?.windows ?: listOf(TimeWindow())) }
  var error by remember { mutableStateOf<String?>(null) }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(if (initial == null) "添加事项" else "编辑事项") },
    text = {
      Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(value = title, onValueChange = { title = it.take(80); error = null }, label = { Text("事项名称") }, singleLine = true)
        Text("适用星期")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
          weekdayLabels.forEachIndexed { index, label ->
            FilterChip(selected = index + 1 in weekdays, onClick = {
              weekdays = if (index + 1 in weekdays) weekdays - (index + 1) else weekdays + (index + 1)
            }, label = { Text(label) }, modifier = Modifier.weight(1f).padding(horizontal = 1.dp))
          }
        }
        Text("时间窗口（HH:mm；不支持跨午夜）")
        windows.forEachIndexed { index, window ->
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedTextField(value = window.start, onValueChange = { value ->
                windows = windows.toMutableList().also { it[index] = window.copy(start = value.take(5)) }
              }, label = { Text("建议开始") }, singleLine = true, modifier = Modifier.weight(1f))
              OutlinedTextField(value = window.end, onValueChange = { value ->
                windows = windows.toMutableList().also { it[index] = window.copy(end = value.take(5)) }
              }, label = { Text("结束") }, singleLine = true, modifier = Modifier.weight(1f))
            }
            if (windows.size > 1) TextButton(onClick = { windows = windows.filterIndexed { i, _ -> i != index } }) { Text("移除此窗口") }
          }
        }
        OutlinedButton(onClick = { windows = windows + TimeWindow(start = "18:00", end = "22:00") }) { Text("添加时间窗口") }
        Text("适用日零点起至结束前均可随离家提醒；各窗口完成状态独立，结束即失效。外出期间修改只在下一轮生效。", style = MaterialTheme.typography.bodySmall)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
      }
    },
    confirmButton = { TextButton(onClick = {
      when {
        title.isBlank() -> error = "请填写事项名称。"
        weekdays.isEmpty() -> error = "至少选择一个适用星期。"
        windows.isEmpty() || windows.any { !TaskRules.isValidWindow(it) } -> error = "时间必须为 HH:mm，且结束时间晚于开始时间。"
        else -> onSave(ReminderTask(initial?.id ?: UUID.randomUUID().toString(), title.trim(), weekdays, windows, initial?.enabled ?: true))
      }
    }) { Text("保存") } },
    dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
  )
}
