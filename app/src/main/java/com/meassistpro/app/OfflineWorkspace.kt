package com.meassistpro.app

import android.content.Context
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import java.time.Instant
import java.util.UUID

// Standalone, single-device workspace. Never grants access to the remote API.
internal class LocalWorkspaceStore(context: Context) {
    private val prefs=context.getSharedPreferences("offline_workspace_v1",Context.MODE_PRIVATE)
    private fun derive(password:String,salt:ByteArray):ByteArray {
        val spec=PBEKeySpec(password.toCharArray(),salt,210000,256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
    @Synchronized fun needsPasswordChange() = !prefs.contains("verifier")
    @Synchronized fun authenticate(id:String,password:String):Boolean {
        if(id!="MEADMIN01") return false
        val stored=prefs.getString("verifier",null)
        // Public initial setup credential: only usable before a new local password is set.
        if(stored==null) return MessageDigest.isEqual(password.toByteArray(Charsets.UTF_8),"MEAdmin@2026".toByteArray(Charsets.UTF_8))
        val salt=Base64.decode(prefs.getString("salt",""),Base64.NO_WRAP)
        return MessageDigest.isEqual(Base64.decode(stored,Base64.NO_WRAP),derive(password,salt))
    }
    @Synchronized fun changePassword(current:String,next:String) {
        require(authenticate("MEADMIN01",current)){"Incorrect current password"}
        require(next.length>=12 && next!="MEAdmin@2026"){"Choose a new password of at least 12 characters"}
        val salt=ByteArray(16).also{SecureRandom().nextBytes(it)}
        val verifier=derive(next,salt)
        check(prefs.edit().putString("salt",Base64.encodeToString(salt,Base64.NO_WRAP)).putString("verifier",Base64.encodeToString(verifier,Base64.NO_WRAP)).commit()){"Could not save password"}
    }
    @Synchronized fun tickets() = JSONArray(prefs.getString("tickets","[]"))
    @Synchronized fun engineers() = JSONArray(prefs.getString("engineers","[]"))

    private fun requireSetup() = check(!needsPasswordChange()){"Change the setup password first"}
    private fun find(records:JSONArray,id:String):JSONObject =
        (0 until records.length()).map{records.getJSONObject(it)}.firstOrNull{it.getString("id")==id}
            ?: error("Record not found")
    private fun activeAssignment(records:JSONArray,id:String):Boolean =
        (0 until records.length()).map{records.getJSONObject(it)}.any{
            it.optString("engineer")==id && LocalDispatchRules.isActive(it.getString("status"))
        }
    private fun recordEvent(ticket:JSONObject,event:String){
        val history=ticket.optJSONArray("history") ?: JSONArray()
        history.put(JSONObject().put("event",event).put("at",Instant.now().toString()).put("actor","MEADMIN01"))
        ticket.put("history",history)
    }
    @Synchronized fun addEngineer(id:String,name:String,skills:String){
        requireSetup()
        val key=id.trim().uppercase(java.util.Locale.ROOT)
        require(key.matches(Regex("[A-Z0-9_-]{1,40}"))){"Use an engineer ID of 1–40 letters, numbers, underscores or hyphens"}
        require(name.isNotBlank() && name.length<=100){"Enter an engineer name (max 100 characters)"}
        val categories=skills.split(",").map{it.trim().lowercase(java.util.Locale.ROOT)}.filter{it.isNotBlank()}.distinct()
        require(categories.isNotEmpty() && categories.size<=30 && categories.all{it.length<=100}){"Enter at least one skill category"}
        val rows=engineers()
        require((0 until rows.length()).none{rows.getJSONObject(it).getString("id")==key}){"Engineer ID already exists"}
        rows.put(JSONObject().put("id",key).put("name",name.trim()).put("skills",JSONArray(categories)).put("availability","OFFLINE").put("updated_at",Instant.now().toString()))
        check(prefs.edit().putString("engineers",rows.toString()).commit()){"Could not save engineer"}
    }
    @Synchronized fun setAvailability(id:String,status:String){
        requireSetup()
        require(status in listOf("AVAILABLE","BREAK","OFFLINE"))
        val rows=engineers()
        val row=find(rows,id)
        require(!activeAssignment(tickets(),id)){"Engineer has an active ticket"}
        row.put("availability",status).put("updated_at",Instant.now().toString())
        check(prefs.edit().putString("engineers",rows.toString()).commit()){"Could not update availability"}
    }
    @Synchronized fun assign(id:String,engineerId:String,eta:Int){
        requireSetup()
        val rows=tickets()
        val ticket=find(rows,id)
        val e=find(engineers(),engineerId)
        val skills=e.getJSONArray("skills")
        val skillList=(0 until skills.length()).map{skills.getString(it)}
        LocalDispatchRules.validateAssignment(ticket.getString("status"),e.getString("availability"),activeAssignment(rows,engineerId),skillList,ticket.getString("category"),eta)
        ticket.put("engineer",engineerId).put("eta_minutes",eta).put("status","ASSIGNED").put("assigned_at",Instant.now().toString())
        recordEvent(ticket,"ASSIGNED:"+engineerId)
        save(rows)
    }
    @Synchronized fun start(id:String){
        requireSetup()
        val rows=tickets()
        val ticket=find(rows,id)
        require(ticket.getString("status")=="ASSIGNED"){"Ticket must be assigned first"}
        ticket.put("status","IN_PROGRESS").put("started_at",Instant.now().toString())
        recordEvent(ticket,"IN_PROGRESS")
        save(rows)
    }
    @Synchronized fun resolve(id:String,solution:String){
        requireSetup()
        require(solution.isNotBlank()){"Enter the actual solution"}
        val rows=tickets()
        val ticket=find(rows,id)
        require(ticket.getString("status")=="IN_PROGRESS"){"Start troubleshooting first"}
        ticket.put("status","RESOLVED").put("solution",solution.trim()).put("resolved_at",Instant.now().toString())
        recordEvent(ticket,"RESOLVED")
        save(rows)
    }
    private fun save(tickets:JSONArray) {
        check(prefs.edit().putString("tickets",tickets.toString()).commit()){"Could not save local tickets"}
    }
    @Synchronized fun create(line:String,model:String,category:String,description:String,quantity:Int,impact:String) {
        check(!needsPasswordChange()){"Change the public setup password before storing tickets"}
        require(listOf(line,model,category,description).all{it.isNotBlank()})
        require(quantity in 0..1000000)
        require(impact in listOf("STOPPED","REDUCED","RUNNING"))
        require(listOf(line,model,category).all{it.length<=100} && description.length<=4000){"Ticket text too long"}
        val records=tickets()
        val ticket=JSONObject().put("id","LOCAL-"+UUID.randomUUID().toString()).put("line",line.trim()).put("model",model.trim()).put("category",category.trim()).put("description",description.trim()).put("quantity",quantity).put("impact",impact).put("priority",when(impact){"STOPPED"->1;"REDUCED"->2;else->3}).put("status","OPEN").put("created_at",Instant.now().toString())
        recordEvent(ticket,"CREATED")
        records.put(ticket)
        save(records)
    }
    @Synchronized fun close(id:String,solution:String) {
        check(!needsPasswordChange())
        require(solution.isNotBlank()){"Enter the actual solution"}
        val records=tickets()
        for(i in 0 until records.length()){
            val ticket=records.getJSONObject(i)
            if(ticket.getString("id")==id && ticket.getString("status")=="RESOLVED"){
                ticket.put("status","CLOSED").put("verification_note",solution.trim()).put("closed_at",Instant.now().toString())
                recordEvent(ticket,"PRODUCTION_VERIFIED")
                save(records)
                return
            }
        }
        error("Resolved ticket not found")
    }
}

@Composable
internal fun OfflineWorkspace(store:LocalWorkspaceStore,onSignOut:()->Unit){
    var changeRequired by remember { mutableStateOf(store.needsPasswordChange()) }
    var records by remember { mutableStateOf(store.tickets()) }
    var engineerRecords by remember { mutableStateOf(store.engineers()) }
    var engineerId by remember { mutableStateOf("") }
    var engineerName by remember { mutableStateOf("") }
    var engineerSkills by remember { mutableStateOf("Testing") }
    var repairTarget by remember { mutableStateOf("15") }
    var clock by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) { while(true){ kotlinx.coroutines.delay(15000);clock=Instant.now() } }
    var line by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Testing") }
    var issue by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf("0") }
    var impact by remember { mutableStateOf("RUNNING") }
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var changing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf("") }
    var solution by remember { mutableStateOf("") }
    val scope=rememberCoroutineScope()
    fun perform(action:()->Unit,done:()->Unit={}){
        if(busy)return
        busy=true;message=""
        scope.launch {
            try { withContext(Dispatchers.IO){action()};records=store.tickets();engineerRecords=store.engineers();clock=Instant.now();done() }
            catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){message=e.message ?: "Local operation failed"}
            finally {busy=false}
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
        Text("ME Assist Pro",style=MaterialTheme.typography.headlineMedium)
        Text("MEADMIN01 · Local administrator")
        Text("Offline mode · This device only",color=MaterialTheme.colorScheme.primary)
        Text("Availability and progress are entered by the local administrator. No remote employee tracking or shared tickets.",style=MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
            OutlinedButton(enabled=!busy,onClick=onSignOut){Text("Sign out")}
            if(!changeRequired) OutlinedButton(enabled=!busy,onClick={changing=!changing}){Text("Change password")}
        }
        if(changeRequired || changing){
            Text(if(changeRequired) "Initial setup: change the public password before recording tickets." else "Change local password",style=MaterialTheme.typography.titleMedium)
            OutlinedTextField(current,{current=it},label={Text("Current password")},visualTransformation=PasswordVisualTransformation(),enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(next,{next=it},label={Text("New password (12+ characters)")},visualTransformation=PasswordVisualTransformation(),enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(confirm,{confirm=it},label={Text("Confirm new password")},visualTransformation=PasswordVisualTransformation(),enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
            Button(enabled=!busy && current.isNotEmpty() && next.length>=12 && next==confirm,onClick={
                val old=current;val replacement=next
                perform({store.changePassword(old,replacement)},{current="";next="";confirm="";changing=false;changeRequired=false;message="Local password updated"})
            }){Text("Save password")}
        }
        val all=(0 until records.length()).map{records.getJSONObject(it)}
        val roster=(0 until engineerRecords.length()).map{engineerRecords.getJSONObject(it)}
        val open=all.count{it.getString("status")!="CLOSED"}
        val available=roster.count{ e -> e.getString("availability")=="AVAILABLE" && all.none{it.optString("engineer")==e.getString("id") && LocalDispatchRules.isActive(it.getString("status"))}}
        Text("Open: $open | Closed: ${records.length()-open} | Available: $available",style=MaterialTheme.typography.titleLarge)
        if(!changeRequired){
            Text("Engineer management",style=MaterialTheme.typography.titleLarge)
            OutlinedTextField(engineerId,{engineerId=it},label={Text("Engineer ID")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            OutlinedTextField(engineerName,{engineerName=it},label={Text("Engineer name")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            OutlinedTextField(engineerSkills,{engineerSkills=it},label={Text("Skills (comma separated)")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            Button(enabled=!busy && engineerId.isNotBlank() && engineerName.isNotBlank() && engineerSkills.isNotBlank(),onClick={
                val id=engineerId;val name=engineerName;val skills=engineerSkills
                perform({store.addEngineer(id,name,skills)},{engineerId="";engineerName="";message="Engineer saved locally"})
            }){Text("Add engineer")}
            if(roster.isEmpty())Text("No local engineers. Add a real engineer and record availability.")
            roster.forEach{e ->
                val eid=e.getString("id")
                val task=all.firstOrNull{it.optString("engineer")==eid && LocalDispatchRules.isActive(it.getString("status"))}
                Card(Modifier.fillMaxWidth()){
                    Column(Modifier.padding(12.dp)){
                        Text(e.getString("name")+" · "+eid,style=MaterialTheme.typography.titleMedium)
                        Text("Recorded status: "+if(task!=null)"BUSY" else e.getString("availability"))
                        Text("Skills: "+e.getJSONArray("skills").toString())
                        Text("Availability updated: "+e.getString("updated_at"),style=MaterialTheme.typography.bodySmall)
                        if(task!=null){
                            Text("Ticket: "+task.getString("id"))
                            Text("Estimated repair remaining: "+LocalDispatchRules.remainingMinutes(task.getInt("eta_minutes"),task.optString("started_at"),clock)+" min")
                        } else Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){
                            listOf("AVAILABLE","BREAK","OFFLINE").forEach{ status ->
                                FilterChip(selected=e.getString("availability")==status,enabled=!busy,onClick={perform({store.setAvailability(eid,status)})},label={Text(status)})
                            }
                        }
                    }
                }
            }
            Text("Raise local ticket",style=MaterialTheme.typography.titleLarge)
            OutlinedTextField(line,{line=it},label={Text("Line / department")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            OutlinedTextField(model,{model=it},label={Text("Product model")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            OutlinedTextField(category,{category=it},label={Text("Issue category")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            OutlinedTextField(issue,{issue=it},label={Text("Issue description")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            OutlinedTextField(quantity,{quantity=it},label={Text("Affected NOS")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){
                listOf("RUNNING","REDUCED","STOPPED").forEach { value -> FilterChip(selected=impact==value,enabled=!busy,onClick={impact=value},label={Text(value)}) }
            }
            Button(enabled=!busy && listOf(line,model,category,issue).all{it.isNotBlank()} && quantity.toIntOrNull()?.let{it in 0..1000000}==true,onClick={
                val l=line;val m=model;val c=category;val d=issue;val q=quantity.toInt();val i=impact
                perform({store.create(l,m,c,d,q,i)},{issue="";quantity="0";message="Ticket saved on this device"})
            },modifier=Modifier.fillMaxWidth()){Text("Save ticket")}
        }
        Text("Local ticket history",style=MaterialTheme.typography.titleLarge)
        if(records.length()==0) Text("No tickets recorded")
        for(ticket in all.sortedWith(compareBy<JSONObject>{it.getString("status")=="CLOSED"}.thenBy{it.getInt("priority")}.thenBy{it.getString("created_at")})){
            val id=ticket.getString("id")
            Card(Modifier.fillMaxWidth()){
                Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
                    Text("P"+ticket.getInt("priority")+" · "+ticket.getString("status"),style=MaterialTheme.typography.titleMedium)
                    Text(ticket.getString("line")+" · "+ticket.getString("model"))
                    Text(id+" · "+ticket.getString("created_at"))
                    Text(ticket.getString("description"))
                    if(ticket.has("solution")) Text("Solution: "+ticket.getString("solution"))
                    val status=ticket.getString("status")
                    if(ticket.has("engineer"))Text("Engineer: "+ticket.getString("engineer"))
                    if(LocalDispatchRules.isActive(status)){
                        val remaining=LocalDispatchRules.remainingMinutes(ticket.getInt("eta_minutes"),ticket.optString("started_at"),clock)
                        Text("Repair target: "+ticket.getInt("eta_minutes")+" min | Remaining: "+remaining+" min")
                        if(status=="IN_PROGRESS" && remaining==0)Text("Repair target reached or exceeded",color=MaterialTheme.colorScheme.error)
                    }
                    if(!changeRequired){
                        when(status){
                            "OPEN" -> {
                                if(selected==id){
                                    OutlinedTextField(repairTarget,{repairTarget=it},label={Text("Estimated repair minutes")},enabled=!busy,modifier=Modifier.fillMaxWidth())
                                    val candidates=roster.filter{e ->
                                        val skills=e.getJSONArray("skills")
                                        e.getString("availability")=="AVAILABLE" && all.none{it.optString("engineer")==e.getString("id") && LocalDispatchRules.isActive(it.getString("status"))} &&
                                        (0 until skills.length()).any{skills.getString(it).equals(ticket.getString("category").trim(),ignoreCase=true)}
                                    }
                                    if(candidates.isEmpty())Text("No available engineer with matching skills")
                                    candidates.forEach{e ->
                                        val eid=e.getString("id")
                                        Button(enabled=!busy && repairTarget.toIntOrNull()?.let{it in 1..10080}==true,onClick={
                                            val minutes=repairTarget.toInt()
                                            perform({store.assign(id,eid,minutes)},{selected="";message="Ticket assigned locally"})
                                        }){Text("Assign "+e.getString("name"))}
                                    }
                                } else OutlinedButton(enabled=!busy,onClick={selected=id;repairTarget="15"}){Text("Assign engineer")}
                            }
                            "ASSIGNED" -> Button(enabled=!busy,onClick={perform({store.start(id)},{message="Repair started"})}){Text("Record repair start")}
                            "IN_PROGRESS","RESOLVED" -> {
                                if(selected==id){
                                    OutlinedTextField(solution,{solution=it},label={Text(if(status=="IN_PROGRESS")"Actual solution" else "Production verification note")},enabled=!busy,modifier=Modifier.fillMaxWidth())
                                    Button(enabled=!busy && solution.isNotBlank(),onClick={
                                        val s=solution
                                        perform({if(status=="IN_PROGRESS")store.resolve(id,s) else store.close(id,s)},{selected="";solution="";message="Ticket updated locally"})
                                    }){Text(if(status=="IN_PROGRESS")"Confirm resolution" else "Confirm production verification")}
                                } else OutlinedButton(enabled=!busy,onClick={selected=id;solution=""}){Text(if(status=="IN_PROGRESS")"Record solution" else "Verify and close")}
                            }
                        }
                    }
                    ticket.optJSONArray("history")?.let{ history ->
                        for(j in 0 until history.length()){
                            val event=history.getJSONObject(j)
                            Text(event.getString("event")+" · "+event.getString("at"),style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    if(ticket.has("verification_note"))Text("Verified: "+ticket.getString("verification_note"))
                }
            }
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(message.isNotBlank())Text(message)
    }
}
