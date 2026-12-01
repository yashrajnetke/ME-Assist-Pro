package com.meassistpro.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import java.net.URL
import javax.net.ssl.HttpsURLConnection

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF12304A))) { Surface { Assist() } } }
    }
}

private suspend fun requestBytes(origin: String, path: String, token: String = "", method: String = "GET", data: JSONObject? = null): ByteArray = withContext(Dispatchers.IO) {
    val url = URL(origin.trimEnd('/') + path)
    require(url.protocol == "https" && url.userInfo == null) { "Use the company HTTPS server" }
    val conn = url.openConnection() as HttpsURLConnection
    try {
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.requestMethod = method
        if (token.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
        if (data != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(data.toString().toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val result = (if(code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() } ?: byteArrayOf()
        if(code !in 200..299) throw IllegalStateException("Server response $code: " + result.toString(Charsets.UTF_8).take(350))
        result
    } finally { conn.disconnect() }
}

private suspend fun request(origin: String, path: String, token: String = "", method: String = "GET", data: JSONObject? = null): String =
    requestBytes(origin,path,token,method,data).toString(Charsets.UTF_8)

@Composable
private fun Assist() {
    val context=LocalContext.current
    val scope = rememberCoroutineScope()
    var origin by remember { mutableStateOf("") }
    var employee by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var larPreview by remember { mutableStateOf<JSONObject?>(null) }
    var larData by remember { mutableStateOf("") }
    var exportSource by remember { mutableStateOf("tickets") }
    var summary by remember { mutableStateOf(JSONObject()) }
    var lastRefresh by remember { mutableStateOf("") }
    var refreshError by remember { mutableStateOf("") }
    var skillCategories by remember { mutableStateOf("") }
    var tickets by remember { mutableStateOf(JSONArray()) }
    var engineers by remember { mutableStateOf(JSONArray()) }
    var downtime by remember { mutableStateOf(JSONObject()) }
    var restartNote by remember { mutableStateOf("") }
    var line by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Testing") }
    var description by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf("0") }
    var impact by remember { mutableStateOf("RUNNING") }
    var selectedEngineer by remember { mutableStateOf("") }
    var eta by remember { mutableStateOf("15") }
    var solution by remember { mutableStateOf("") }
    suspend fun refresh() {
        val currentToken=token
        val nextTickets=JSONArray(request(origin,"/tickets",currentToken))
        val nextEngineers=JSONArray(request(origin,"/engineers",currentToken))
        val nextDowntime=if(role in listOf("admin","supervisor","engineer")) JSONObject(request(origin,"/downtime",currentToken)) else JSONObject()
        if(token==currentToken && currentToken.isNotBlank()){
            tickets=nextTickets
            engineers=nextEngineers
            downtime=nextDowntime
            lastRefresh=java.time.LocalTime.now().withNano(0).toString()
            refreshError=""
        }
    }
    LaunchedEffect(token) {
        while(token.isNotBlank()) {
            delay(15000)
            if(!busy) {
                busy=true
                try { refresh() }
                catch(e: CancellationException) { throw e }
                catch(e: Exception) { refreshError="Automatic refresh failed; displayed data may be stale." }
                finally { busy=false }
            }
        }
    }
    fun runTask(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try { block() } catch(e: Exception) { message = e.message ?: "Request failed" } finally { busy = false }
        }
    }
    val pickLar=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){ uri ->
        if(uri!=null && token.isNotBlank() && role=="admin") runTask {
            val bytes=withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val out=java.io.ByteArrayOutputStream()
                    val buffer=ByteArray(8192)
                    while(true){
                        val n=stream.read(buffer)
                        if(n<0) break
                        require(out.size()+n<=2000000){"Workbook exceeds 2 MB"}
                        out.write(buffer,0,n)
                    }
                    out.toByteArray()
                } ?: error("Cannot open workbook")
            }
            larData=Base64.encodeToString(bytes,Base64.NO_WRAP)
            larPreview=JSONObject(request(origin,"/lar/import/preview",token,"POST",JSONObject().put("content_base64",larData)))
        }
    }
    val saveLar=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")){ uri ->
        if(uri!=null && token.isNotBlank()) runTask {
            val bytes=requestBytes(origin,"/lar/export?source=$exportSource",token)
            withContext(Dispatchers.IO){context.contentResolver.openOutputStream(uri)?.use{it.write(bytes)} ?: error("Cannot save workbook")}
            message="LAR workbook saved"
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("ME Assist Pro",style=MaterialTheme.typography.headlineMedium)
        if (token.isBlank()) {
            Text("Employee sign in")
            OutlinedTextField(origin,{origin=it},label={Text("HTTPS server URL")},singleLine=true)
            OutlinedTextField(employee,{employee=it},label={Text("Employee ID")},singleLine=true)
            OutlinedTextField(password,{password=it},label={Text("Password")},visualTransformation=PasswordVisualTransformation(),singleLine=true)
            Button(enabled=!busy,onClick={runTask {
                val r=JSONObject(request(origin,"/login",method="POST",data=JSONObject().put("employee",employee).put("password",password)))
                token=r.getString("token"); role=r.getString("role"); password=""; refresh()
            }}) { Text("Sign in") }
        } else {
            Text("$employee · $role")
            Text(if(lastRefresh.isBlank()) "Not yet synchronized" else "Last synchronized: $lastRefresh · refresh every 15 sec")
            if(refreshError.isNotBlank()) Text(refreshError,color=MaterialTheme.colorScheme.error)
            val allTickets=(0 until tickets.length()).map{tickets.getJSONObject(it)}
            val active=allTickets.count{it.getString("status")!="CLOSED"}
            val critical=allTickets.count{it.getString("status")!="CLOSED" && it.getInt("priority")==1}
            val available=(0 until engineers.length()).count{engineers.getJSONObject(it).getString("availability")=="AVAILABLE"}
            Text("Open: $active | Critical: $critical | Available engineers: $available",style=MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Button(enabled=!busy,onClick={runTask {refresh()}}){Text("Refresh")}
                OutlinedButton(enabled=!busy,onClick={token="";role="";tickets=JSONArray();engineers=JSONArray();downtime=JSONObject();restartNote="";larData="";larPreview=null;summary=JSONObject();message=""}){Text("Sign out locally")}
            }
            if(role in listOf("operator","supervisor","admin")) {
                Text("Raise ticket",style=MaterialTheme.typography.titleLarge)
                OutlinedTextField(line,{line=it},label={Text("Line / department")})
                OutlinedTextField(model,{model=it},label={Text("Model")})
                OutlinedTextField(category,{category=it},label={Text("Issue category")})
                OutlinedTextField(description,{description=it},label={Text("Issue description")})
                OutlinedTextField(quantity,{quantity=it},label={Text("Affected NOS")})
                Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    listOf("RUNNING","REDUCED","STOPPED").forEach { value ->
                        FilterChip(selected=impact==value,onClick={impact=value},label={Text(value)})
                    }
                }
                Button(enabled=!busy && line.isNotBlank() && model.isNotBlank() && description.isNotBlank() && quantity.toIntOrNull()?.let{it>=0}==true,onClick={runTask {
                    request(origin,"/tickets",token,"POST",JSONObject().put("line",line).put("model",model).put("category",category).put("description",description).put("quantity",quantity.toInt()).put("impact",impact))
                    description="";message="Ticket created";refresh()
                }}){Text("Submit ticket")}
            }
            if(role in listOf("admin","supervisor","engineer") && downtime.has("events")){
                Text("Production downtime",style=MaterialTheme.typography.titleLarge)
                Text("Reported stopped lines: "+downtime.optInt("stopped_lines")+" | Last 24h line-minutes: "+downtime.optLong("total_line_seconds")/60)
                if(role in listOf("admin","supervisor")) OutlinedTextField(restartNote,{restartNote=it},label={Text("Production restart confirmation note")})
                val events=downtime.getJSONArray("events")
                for(i in 0 until events.length()){
                    val event=events.getJSONObject(i)
                    if(event.isNull("ended_at")){
                        Card(Modifier.fillMaxWidth()){
                            Column(Modifier.padding(12.dp)){
                                Text(event.getString("line")+" — reported stopped")
                                Text("Elapsed: "+event.optLong("elapsed_seconds")/60+" min")
                                if(role in listOf("admin","supervisor")) Button(enabled=!busy && restartNote.isNotBlank(),onClick={runTask{
                                    request(origin,"/downtime/"+event.getInt("id")+"/restart",token,"POST",JSONObject().put("note",restartNote))
                                    restartNote=""
                                    refresh()
                                }}){Text("Confirm production restarted")}
                            }
                        }
                    }
                }
            }
            Text("Engineer availability",style=MaterialTheme.typography.titleLarge)
            if(role=="engineer") {
                Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    listOf("AVAILABLE","BREAK","OFFLINE").forEach { status ->
                        OutlinedButton(enabled=!busy,onClick={runTask{request(origin,"/availability",token,"PUT",JSONObject().put("status",status));refresh()}}){Text(status.lowercase())}
                    }
                }
            }
            for(i in 0 until engineers.length()) {
                val e=engineers.getJSONObject(i)
                Text(e.getString("id")+" — "+e.getString("availability")+" | updated "+e.optString("availability_at","unknown"))
                if(!e.isNull("ticket")) {
                    Text("Ticket: "+e.getString("ticket")+" | estimated repair remaining: "+e.optString("remaining_repair_minutes","unknown")+" min")
                    if(e.optBoolean("repair_estimate_overdue")) Text("Repair estimate exceeded",color=MaterialTheme.colorScheme.error)
                }
            }
            if(role in listOf("supervisor","admin")) {
                OutlinedTextField(selectedEngineer,{selectedEngineer=it},label={Text("Engineer ID for assignment")})
                OutlinedTextField(eta,{eta=it},label={Text("Estimated repair minutes")})
            }
            if(role=="admin"){
                Text("Dispatch configuration",style=MaterialTheme.typography.titleMedium)
                OutlinedTextField(skillCategories,{skillCategories=it},label={Text("Engineer skills (comma separated)")})
                Button(enabled=!busy && selectedEngineer.isNotBlank(),onClick={runTask {
                    val categories=JSONArray(skillCategories.split(",").map{it.trim()}.filter{it.isNotBlank()})
                    val encoded=android.net.Uri.encode(selectedEngineer)
                    request(origin,"/engineers/$encoded/skills",token,"PUT",JSONObject().put("categories",categories))
                    message="Engineer skills saved"
                }}){Text("Save engineer skills")}
                OutlinedTextField(category,{category=it},label={Text("Category for repair target")})
                Button(enabled=!busy && category.isNotBlank() && eta.toIntOrNull()?.let{it in 1..10080}==true,onClick={runTask {
                    val encoded=android.net.Uri.encode(category)
                    request(origin,"/category-targets/$encoded",token,"PUT",JSONObject().put("eta_minutes",eta.toInt()))
                    message="Category repair target saved"
                }}){Text("Save category target")}
            }
            if(role=="engineer") OutlinedTextField(solution,{solution=it},label={Text("Resolution notes")})
            if(role in listOf("supervisor","admin")) {
                Button(enabled=!busy,onClick={runTask {
                    val result=JSONObject(request(origin,"/dispatch",token,"POST"))
                    message="Automatically assigned "+result.getJSONArray("assigned").length()+" tickets"
                    refresh()
                }}){Text("Dispatch priority queue")}
            }
            if(role in listOf("admin","supervisor")){
                Text("LAR reports",style=MaterialTheme.typography.titleLarge)
                if(role=="admin"){
                    Button(enabled=!busy,onClick={larData="";larPreview=null;pickLar.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))}){Text("Preview historical LAR workbook")}
                    larPreview?.let{ p ->
                        Text("Rows: "+p.getInt("count")+" | Already imported: "+p.getBoolean("already_imported"))
                        val warnings=p.getJSONArray("warnings")
                        for(i in 0 until warnings.length()) Text(warnings.getString(i))
                        val sample=p.getJSONArray("sample")
                        for(i in 0 until sample.length()){
                            val r=sample.getJSONObject(i)
                            Text(r.getString("sheet")+" row "+r.getInt("row")+": "+r.optString("issue"))
                        }
                        Button(enabled=!busy && larData.isNotBlank() && !p.getBoolean("already_imported"),onClick={runTask{
                            val r=JSONObject(request(origin,"/lar/import",token,"POST",JSONObject().put("content_base64",larData).put("confirm_digest",p.getString("digest"))))
                            message="Imported "+r.getInt("imported")+" historical rows"
                            larData="";larPreview=null
                        }}){Text("Confirm historical import")}
                    }
                }
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    Button(enabled=!busy,onClick={exportSource="tickets";saveLar.launch("Live-LAR.xlsx")}){Text("Export tickets")}
                    OutlinedButton(enabled=!busy,onClick={exportSource="historical";saveLar.launch("Historical-LAR.xlsx")}){Text("Export history")}
                }
                Button(enabled=!busy,onClick={runTask{summary=JSONObject(request(origin,"/reports/summary",token))}}){Text("Load summary")}
                if(summary.has("categories")){
                    Text("Historical rows: "+summary.optInt("historical_records"))
                    val mean=summary.optDouble("mean_closed_repair_seconds",Double.NaN)
                    Text(if(mean.isNaN()) "Mean closed repair time: no samples" else "Mean closed repair: "+(mean/60).toInt()+" min")
                    val categories=summary.getJSONArray("categories")
                    for(i in 0 until categories.length()){
                        val r=categories.getJSONObject(i)
                        Text(r.getString("category")+": "+r.getInt("count"))
                    }
                }
            }
            Text("Ticket queue",style=MaterialTheme.typography.titleLarge)
            for(i in 0 until tickets.length()) {
                val t=tickets.getJSONObject(i)
                val id=t.getString("id")
                val status=t.getString("status")
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                        Text("P"+t.getInt("priority")+" · "+status,style=MaterialTheme.typography.titleMedium)
                        Text(id+" · "+t.getString("line")+" · "+t.getString("model"))
                        Text(t.getString("description"))
                        Text("Engineer: "+t.optString("engineer")+" | repair target: "+t.optString("eta_minutes")+" min")
                        if(!t.isNull("remaining_repair_minutes")) Text("Estimated remaining repair: "+t.getInt("remaining_repair_minutes")+" min")
                        if(!t.isNull("open_age_seconds")) Text("Ticket age: "+t.getLong("open_age_seconds")/60+" min")
                        if(!t.isNull("repair_elapsed_seconds")) Text("Repair elapsed: "+t.getLong("repair_elapsed_seconds")/60+" min")
                        if(t.optBoolean("repair_estimate_overdue")) Text("Repair estimate exceeded",color=MaterialTheme.colorScheme.error)
                        if(!t.isNull("solution")) Text("Solution: "+t.getString("solution"))
                        if(role in listOf("supervisor","admin") && status in listOf("NEW","REOPENED")) {
                            Button(enabled=!busy && selectedEngineer.isNotBlank() && eta.toIntOrNull()?.let{it>0}==true,onClick={runTask {
                                request(origin,"/tickets/$id/assign",token,"POST",JSONObject().put("engineer",selectedEngineer).put("eta_minutes",eta.toInt()));refresh()
                            }}){Text("Assign")}
                        }
                        val action=when {
                            role=="engineer" && t.optString("engineer")==employee -> when(status) {"ASSIGNED"->"accept";"ACCEPTED"->"start";"IN_PROGRESS"->"resolve";else->""}
                            role in listOf("supervisor","admin") && status=="RESOLVED" -> "verify"
                            role in listOf("supervisor","admin") && status=="CLOSED" -> "reopen"
                            else -> ""
                        }
                        if(action.isNotEmpty()) Button(enabled=!busy && (action!="resolve" || solution.isNotBlank()),onClick={runTask {
                            request(origin,"/tickets/$id/transition",token,"POST",JSONObject().put("action",action).put("solution",solution));refresh()
                        }}){Text(action.replaceFirstChar{it.uppercase()})}
                    }
                }
            }
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(message.isNotBlank()) Text(message)
    }
}
