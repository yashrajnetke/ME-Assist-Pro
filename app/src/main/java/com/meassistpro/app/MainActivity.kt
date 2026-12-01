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
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.shape.RoundedCornerShape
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
    val preferences=remember(context){context.getSharedPreferences("connection",android.content.Context.MODE_PRIVATE)}
    var origin by remember { mutableStateOf(preferences.getString("origin", "") ?: "") }
    val localStore=remember(context){LocalWorkspaceStore(context)}
    var offlineMode by remember { mutableStateOf(origin.isBlank()) }
    var localSignedIn by remember { mutableStateOf(false) }
    var setupOpen by remember { mutableStateOf(false) }
    var originDraft by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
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
    if(localSignedIn){
        OfflineWorkspace(localStore, onSignOut={localSignedIn=false;password="";message=""})
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (token.isBlank()) {
            val canSignIn=!busy && (offlineMode || origin.isNotBlank()) && employee.isNotBlank() && password.isNotEmpty()
            val signIn: () -> Unit = {
                if(canSignIn) runTask {
                    if(offlineMode){
                        val valid=withContext(Dispatchers.IO){localStore.authenticate(employee.trim(),password)}
                        require(valid){"Incorrect local employee ID or password"}
                        password="";passwordVisible=false;localSignedIn=true
                    } else {
                        val r=JSONObject(request(origin,"/login",method="POST",data=JSONObject().put("employee",employee.trim()).put("password",password)))
                        employee=r.optString("employee",employee.trim())
                        token=r.getString("token"); role=r.getString("role"); password=""; passwordVisible=false; refresh()
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(24.dp),colors=CardDefaults.cardColors(containerColor=Color(0xFF12304A))) {
                Column(Modifier.fillMaxWidth().padding(26.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Surface(shape=RoundedCornerShape(16.dp),color=Color(0xFF284E6A)) {
                        Text("ME",Modifier.padding(horizontal=18.dp,vertical=14.dp),style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold,color=Color.White)
                    }
                    Text("ME Assist Pro",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold,color=Color.White,textAlign=TextAlign.Center)
                    Text("Manufacturing Engineering Assistance",color=Color(0xFFC9DAE8),textAlign=TextAlign.Center)
                    Text("Report faster. Resolve smarter.",style=MaterialTheme.typography.bodySmall,color=Color(0xFFC9DAE8))
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("Welcome back",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.SemiBold)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                FilterChip(selected=offlineMode,onClick={if(!busy){offlineMode=true;password="";message=""}},label={Text("Offline login")})
                FilterChip(selected=!offlineMode,onClick={if(!busy){offlineMode=false;password="";message=""}},label={Text("Company login")})
            }
            Text(if(offlineMode) "Sign in to your private device workspace. No server required." else "Sign in with your company employee account.",style=MaterialTheme.typography.bodyMedium)
            OutlinedTextField(employee,{employee=it},modifier=Modifier.fillMaxWidth(),label={Text("Employee ID")},singleLine=true,enabled=!busy,shape=RoundedCornerShape(14.dp),keyboardOptions=KeyboardOptions(imeAction=ImeAction.Next))
            OutlinedTextField(password,{password=it},modifier=Modifier.fillMaxWidth(),label={Text("Password")},visualTransformation=if(passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),singleLine=true,enabled=!busy,shape=RoundedCornerShape(14.dp),
                trailingIcon={TextButton(onClick={passwordVisible=!passwordVisible}){Text(if(passwordVisible) "Hide" else "Show")}},
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,imeAction=ImeAction.Done),keyboardActions=KeyboardActions(onDone={signIn()}))
            Button(enabled=canSignIn,onClick=signIn,modifier=Modifier.fillMaxWidth().heightIn(min=54.dp),shape=RoundedCornerShape(14.dp)) {
                Text(if(busy && !setupOpen) "Signing in..." else "Sign in")
            }
            if(offlineMode) {
                Text("Offline workspace: tickets are stored only on this phone. No live multi-device engineer status.",style=MaterialTheme.typography.bodySmall)
            } else Surface(modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.surfaceVariant) {
                Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(if(origin.isBlank()) "Company server not configured" else "Company server configured",fontWeight=FontWeight.Medium)
                    Text(if(origin.isBlank()) "Ask your administrator for the company server address. Login is unavailable until setup is complete." else "Server address saved. Internet or company network access is required.",style=MaterialTheme.typography.bodySmall)
                    TextButton(enabled=!busy,onClick={originDraft=origin;setupOpen=true;message=""}){Text(if(origin.isBlank()) "Set up company connection" else "Connection settings")}
                }
            }
            if(!offlineMode) Text("Need access? Contact your company administrator.",modifier=Modifier.fillMaxWidth(),textAlign=TextAlign.Center,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(setupOpen) AlertDialog(
                onDismissRequest={if(!busy) setupOpen=false},
                title={Text("Company connection")},
                text={Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
                    Text("Enter the HTTPS address provided by your company administrator. Only use a server you trust.")
                    OutlinedTextField(originDraft,{originDraft=it},modifier=Modifier.fillMaxWidth(),label={Text("HTTPS server address")},placeholder={Text("https://your-company-server")},singleLine=true,enabled=!busy,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri))
                    if(message.isNotBlank()) Text(message,color=MaterialTheme.colorScheme.error)
                    if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }},
                confirmButton={TextButton(enabled=!busy && originDraft.isNotBlank(),onClick={runTask {
                    val candidate=originDraft.trim().trimEnd('/')
                    val parsed=java.net.URI(candidate)
                    require(parsed.scheme=="https" && !parsed.host.isNullOrBlank() && parsed.userInfo==null && parsed.rawQuery==null && parsed.rawFragment==null && parsed.rawPath.isNullOrEmpty()){"Enter a valid HTTPS server origin without a path"}
                    val status=JSONObject(request(candidate,"/health"))
                    require(status.optString("status")=="ok"){"Server health check failed"}
                    origin=candidate
                    preferences.edit().putString("origin",candidate).apply()
                    password="";passwordVisible=false;setupOpen=false;message="Company connection saved"
                }}){Text("Test and save")}},
                dismissButton={TextButton(enabled=!busy,onClick={setupOpen=false;message=""}){Text("Cancel")}}
            )
        } else {
            Text("ME Assist Pro",style=MaterialTheme.typography.headlineMedium)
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
