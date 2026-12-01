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
    private fun save(tickets:JSONArray) {
        check(prefs.edit().putString("tickets",tickets.toString()).commit()){"Could not save local tickets"}
    }
    @Synchronized fun create(line:String,model:String,category:String,description:String,quantity:Int,impact:String) {
        check(!needsPasswordChange()){"Change the public setup password before storing tickets"}
        require(listOf(line,model,category,description).all{it.isNotBlank()})
        require(quantity in 0..1000000)
        require(impact in listOf("STOPPED","REDUCED","RUNNING"))
        val records=tickets()
        records.put(JSONObject().put("id","LOCAL-"+UUID.randomUUID().toString().take(12)).put("line",line.trim()).put("model",model.trim()).put("category",category.trim()).put("description",description.trim()).put("quantity",quantity).put("impact",impact).put("priority",when(impact){"STOPPED"->1;"REDUCED"->2;else->3}).put("status","OPEN").put("created_at",Instant.now().toString()))
        save(records)
    }
    @Synchronized fun close(id:String,solution:String) {
        check(!needsPasswordChange())
        require(solution.isNotBlank()){"Enter the actual solution"}
        val records=tickets()
        for(i in 0 until records.length()){
            val ticket=records.getJSONObject(i)
            if(ticket.getString("id")==id && ticket.getString("status")=="OPEN"){
                ticket.put("status","CLOSED").put("solution",solution.trim()).put("closed_at",Instant.now().toString())
                save(records)
                return
            }
        }
        error("Open ticket not found")
    }
}

@Composable
internal fun OfflineWorkspace(store:LocalWorkspaceStore,onSignOut:()->Unit){
    var changeRequired by remember { mutableStateOf(store.needsPasswordChange()) }
    var records by remember { mutableStateOf(store.tickets()) }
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
            try { withContext(Dispatchers.IO){action()};records=store.tickets();done() }
            catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){message=e.message ?: "Local operation failed"}
            finally {busy=false}
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
        Text("ME Assist Pro",style=MaterialTheme.typography.headlineMedium)
        Text("MEADMIN01 · Local administrator")
        Text("Offline mode · This device only",color=MaterialTheme.colorScheme.primary)
        Text("No company server, remote engineer availability or shared tickets. Local records do not sync automatically.",style=MaterialTheme.typography.bodySmall)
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
        val open=(0 until records.length()).count{records.getJSONObject(it).getString("status")=="OPEN"}
        Text("Open tickets: $open  |  Closed: ${records.length()-open}",style=MaterialTheme.typography.titleLarge)
        if(!changeRequired){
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
        for(i in records.length()-1 downTo 0){
            val ticket=records.getJSONObject(i)
            val id=ticket.getString("id")
            Card(Modifier.fillMaxWidth()){
                Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
                    Text("P"+ticket.getInt("priority")+" · "+ticket.getString("status"),style=MaterialTheme.typography.titleMedium)
                    Text(ticket.getString("line")+" · "+ticket.getString("model"))
                    Text(id+" · "+ticket.getString("created_at"))
                    Text(ticket.getString("description"))
                    if(ticket.has("solution")) Text("Solution: "+ticket.getString("solution"))
                    if(ticket.getString("status")=="OPEN" && !changeRequired){
                        if(selected==id){
                            OutlinedTextField(solution,{solution=it},label={Text("Actual solution")},enabled=!busy,modifier=Modifier.fillMaxWidth())
                            Button(enabled=!busy && solution.isNotBlank(),onClick={
                                val s=solution
                                perform({store.close(id,s)},{selected="";solution="";message="Ticket closed locally"})
                            }){Text("Confirm closure")}
                        } else OutlinedButton(enabled=!busy,onClick={selected=id;solution=""}){Text("Resolve ticket")}
                    }
                }
            }
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(message.isNotBlank())Text(message)
    }
}
