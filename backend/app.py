import os, sqlite3, secrets, hashlib, hmac, getpass, sys
from contextlib import contextmanager
from datetime import datetime, timezone, timedelta
from fastapi import FastAPI, Depends, HTTPException
from fastapi.security import HTTPBearer, HTTPAuthorizationCredentials
from pydantic import BaseModel, Field
from typing import Literal
from math import ceil
from fastapi.responses import Response
from lar import parse_lar, export_lar, MAX_BYTES
import base64, binascii, json

DB = os.environ.get("ME_DATABASE", "me_assist.db")
app = FastAPI(title="ME Assist Pro", version="0.1.0")
bearer = HTTPBearer(auto_error=False)

def now():
    return datetime.now(timezone.utc).isoformat()

@contextmanager
def db():
    c = sqlite3.connect(DB, timeout=15)
    c.row_factory = sqlite3.Row
    c.execute("PRAGMA foreign_keys=ON")
    try:
        yield c
        c.commit()
    except Exception:
        c.rollback()
        raise
    finally:
        c.close()

def init():
    with db() as c:
        c.executescript("""
        CREATE TABLE IF NOT EXISTS employees(id TEXT PRIMARY KEY, role TEXT NOT NULL, salt TEXT NOT NULL, password_hash TEXT NOT NULL, availability TEXT NOT NULL DEFAULT 'OFFLINE', availability_at TEXT);
        CREATE TABLE IF NOT EXISTS sessions(token_hash TEXT PRIMARY KEY, employee TEXT NOT NULL REFERENCES employees(id), expires TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS tickets(id TEXT PRIMARY KEY, reporter TEXT NOT NULL REFERENCES employees(id), line TEXT NOT NULL, model TEXT NOT NULL, category TEXT NOT NULL, description TEXT NOT NULL, quantity INTEGER NOT NULL, priority INTEGER NOT NULL, impact TEXT NOT NULL, status TEXT NOT NULL, engineer TEXT REFERENCES employees(id), eta_minutes INTEGER, solution TEXT, created_at TEXT NOT NULL, assigned_at TEXT, accepted_at TEXT, started_at TEXT, resolved_at TEXT, closed_at TEXT);
        CREATE TABLE IF NOT EXISTS history(id INTEGER PRIMARY KEY, ticket TEXT NOT NULL REFERENCES tickets(id), actor TEXT NOT NULL REFERENCES employees(id), action TEXT NOT NULL, at TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS skills(employee TEXT NOT NULL REFERENCES employees(id), category TEXT NOT NULL COLLATE NOCASE, PRIMARY KEY(employee,category));
        CREATE TABLE IF NOT EXISTS category_targets(category TEXT PRIMARY KEY COLLATE NOCASE, eta_minutes INTEGER NOT NULL CHECK(eta_minutes BETWEEN 1 AND 10080));
        CREATE TABLE IF NOT EXISTS downtime(id INTEGER PRIMARY KEY, line_key TEXT NOT NULL, line TEXT NOT NULL, started_at TEXT NOT NULL, started_by TEXT NOT NULL REFERENCES employees(id), source_ticket TEXT NOT NULL REFERENCES tickets(id), ended_at TEXT, ended_by TEXT REFERENCES employees(id), restart_note TEXT);
        CREATE TABLE IF NOT EXISTS lar_imports(digest TEXT PRIMARY KEY, imported_by TEXT NOT NULL REFERENCES employees(id), imported_at TEXT NOT NULL, row_count INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS lar_history(id INTEGER PRIMARY KEY, digest TEXT NOT NULL REFERENCES lar_imports(digest), sheet TEXT NOT NULL, source_row INTEGER NOT NULL, record TEXT NOT NULL, UNIQUE(digest,sheet,source_row));
        CREATE UNIQUE INDEX IF NOT EXISTS one_open_stoppage ON downtime(line_key) WHERE ended_at IS NULL;
        CREATE UNIQUE INDEX IF NOT EXISTS one_active_ticket ON tickets(engineer) WHERE status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS');
        """)

def digest(password, salt):
    return hashlib.scrypt(password.encode(), salt=bytes.fromhex(salt), n=16384, r=8, p=1).hex()

def token_hash(token):
    return hashlib.sha256(token.encode()).hexdigest()

def provision(employee, role, password):
    if role not in ("admin", "operator", "engineer", "supervisor") or len(password)<12:
        raise ValueError("Valid role and password of at least 12 characters required")
    salt = secrets.token_hex(16)
    with db() as c:
        c.execute("INSERT INTO employees(id,role,salt,password_hash) VALUES(?,?,?,?)",(employee,role,salt,digest(password,salt)))

def auth(credentials: HTTPAuthorizationCredentials = Depends(bearer)):
    if not credentials:
        raise HTTPException(401,"Authentication required")
    with db() as c:
        user = c.execute("SELECT e.id,e.role FROM sessions s JOIN employees e ON e.id=s.employee WHERE s.token_hash=? AND s.expires>?",(token_hash(credentials.credentials),now())).fetchone()
    if not user:
        raise HTTPException(401,"Session expired or invalid")
    return dict(user)

def require(user,*roles):
    if user["role"] not in roles:
        raise HTTPException(403,"Permission denied")

class Login(BaseModel):
    employee: str = Field(min_length=1,max_length=100)
    password: str = Field(min_length=1,max_length=256)

class Ticket(BaseModel):
    line: str = Field(min_length=1,max_length=100)
    model: str = Field(min_length=1,max_length=100)
    category: str = Field(min_length=1,max_length=100)
    description: str = Field(min_length=1,max_length=4000)
    quantity: int = Field(ge=0,le=1000000)
    impact: Literal["RUNNING","REDUCED","STOPPED"]

class Assignment(BaseModel):
    engineer: str
    eta_minutes: int = Field(ge=1,le=10080)

class Transition(BaseModel):
    action: Literal["accept","start","resolve","verify","reopen"]
    solution: str = Field(default="",max_length=4000)

class Availability(BaseModel):
    status: Literal["AVAILABLE","BREAK","OFFLINE"]

class SkillConfig(BaseModel):
    categories: list[str] = Field(max_length=100)

class TargetConfig(BaseModel):
    eta_minutes: int = Field(ge=1,le=10080)

@app.put("/engineers/{employee}/skills")
def configure_skills(employee: str, body: SkillConfig, user=Depends(auth)):
    require(user,"admin")
    categories=sorted({s.strip().casefold() for s in body.categories if s.strip()})
    if any(len(s)>100 for s in categories):
        raise HTTPException(422,"Skill category too long")
    with db() as c:
        if not c.execute("SELECT 1 FROM employees WHERE id=? AND role='engineer'",(employee,)).fetchone():
            raise HTTPException(404,"Engineer not found")
        c.execute("DELETE FROM skills WHERE employee=?",(employee,))
        c.executemany("INSERT INTO skills VALUES(?,?)",[(employee,s) for s in categories])
    return {"employee":employee,"categories":categories}

@app.put("/category-targets/{category}")
def configure_target(category: str, body: TargetConfig, user=Depends(auth)):
    require(user,"admin")
    category=category.strip().casefold()
    if not category or len(category)>100:
        raise HTTPException(422,"Invalid category")
    with db() as c:
        c.execute("INSERT INTO category_targets VALUES(?,?) ON CONFLICT(category) DO UPDATE SET eta_minutes=excluded.eta_minutes",(category,body.eta_minutes))
    return {"category":category,"eta_minutes":body.eta_minutes}

def dispatch_queue(c, actor):
    cutoff=(datetime.now(timezone.utc)-timedelta(hours=1)).isoformat()
    assigned=[]
    for t in c.execute("SELECT * FROM tickets WHERE status IN ('NEW','REOPENED') ORDER BY priority,created_at,id").fetchall():
        category=t["category"].strip().casefold()
        target=c.execute("SELECT eta_minutes FROM category_targets WHERE category=?",(category,)).fetchone()
        if target is None:
            continue
        e=c.execute("""SELECT e.id FROM employees e JOIN skills s ON e.id=s.employee
            WHERE e.role='engineer' AND e.availability='AVAILABLE' AND e.availability_at>=? AND s.category=?
            AND NOT EXISTS(SELECT 1 FROM tickets t WHERE t.engineer=e.id AND t.status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS'))
            ORDER BY (SELECT COUNT(*) FROM tickets t WHERE t.engineer=e.id AND t.assigned_at>=?), e.id LIMIT 1""",
            (cutoff,category,(datetime.now(timezone.utc)-timedelta(days=1)).isoformat())).fetchone()
        if e:
            c.execute("UPDATE tickets SET engineer=?,eta_minutes=?,status='ASSIGNED',assigned_at=?,accepted_at=NULL,started_at=NULL,resolved_at=NULL,closed_at=NULL,solution=NULL WHERE id=?",(e["id"],target["eta_minutes"],now(),t["id"]))
            audit(c,t["id"],actor,"AUTO_ASSIGNED:"+e["id"])
            assigned.append(t["id"])
    return assigned

@app.post("/dispatch")
def dispatch(user=Depends(auth)):
    require(user,"admin","supervisor")
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        return {"assigned":dispatch_queue(c,user["id"])}

def audit(c, ticket, actor, action):
    c.execute("INSERT INTO history(ticket,actor,action,at) VALUES(?,?,?,?)",(ticket,actor,action,now()))

def get_ticket(c, ticket):
    t = c.execute("SELECT * FROM tickets WHERE id=?",(ticket,)).fetchone()
    if not t:
        raise HTTPException(404,"Ticket not found")
    return dict(t)

@app.post("/logout",status_code=204)
def logout(credentials: HTTPAuthorizationCredentials = Depends(bearer), user=Depends(auth)):
    with db() as c:
        c.execute("DELETE FROM sessions WHERE token_hash=?",(token_hash(credentials.credentials),))
    return Response(status_code=204)

@app.get("/health")
def health():
    return {"status":"ok"}

@app.post("/login")
def login(body: Login):
    with db() as c:
        employee = c.execute("SELECT * FROM employees WHERE id=?",(body.employee,)).fetchone()
        salt = employee["salt"] if employee else "0"*32
        calculated = digest(body.password,salt)
        if not employee or not hmac.compare_digest(calculated,employee["password_hash"]):
            raise HTTPException(401,"Invalid credentials")
        token = secrets.token_urlsafe(32)
        c.execute("INSERT INTO sessions VALUES(?,?,?)",(token_hash(token),employee["id"],(datetime.now(timezone.utc)+timedelta(hours=8)).isoformat()))
        return {"token":token,"employee":employee["id"],"role":employee["role"]}

def seconds_between(start, end):
    if not start or not end:
        return None
    return max(0, int((datetime.fromisoformat(end)-datetime.fromisoformat(start)).total_seconds()))

def ticket_metrics(ticket, as_of):
    t=dict(ticket)
    # Current assignment cycle only; do not infer actual line downtime.
    active=t["status"] in ("ASSIGNED","ACCEPTED","IN_PROGRESS")
    t["response_seconds"]=seconds_between(t["assigned_at"],t["accepted_at"])
    t["repair_elapsed_seconds"]=seconds_between(t["started_at"],t["resolved_at"] or (as_of if t["status"]=="IN_PROGRESS" else None))
    t["open_age_seconds"]=seconds_between(t["created_at"],t["closed_at"] if t["status"]=="CLOSED" else as_of)
    t["remaining_repair_minutes"]=None
    t["repair_estimate_overdue"]=False
    if active and t["eta_minutes"] is not None:
        elapsed=t["repair_elapsed_seconds"] or 0
        t["remaining_repair_minutes"]=max(0,ceil((t["eta_minutes"]*60-elapsed)/60))
        t["repair_estimate_overdue"]=t["status"]=="IN_PROGRESS" and elapsed>t["eta_minutes"]*60
    return t

@app.get("/tickets")
def list_tickets(user=Depends(auth)):
    with db() as c:
        # Single-plant baseline. Operators see own tickets only.
        if user["role"]=="operator":
            rows=c.execute("SELECT * FROM tickets WHERE reporter=? ORDER BY priority,created_at",(user["id"],))
        else:
            rows=c.execute("SELECT * FROM tickets ORDER BY priority,created_at")
        as_of=now()
        return [ticket_metrics(r,as_of) for r in rows]

def line_key(line):
    return " ".join(line.split()).casefold()

def report_stoppage(c, ticket, actor, stamp):
    key=line_key(ticket["line"])
    c.execute("INSERT OR IGNORE INTO downtime(line_key,line,started_at,started_by,source_ticket) VALUES(?,?,?,?,?)",
        (key,ticket["line"].strip(),stamp,actor,ticket["id"]))

class Restart(BaseModel):
    note: str = Field(min_length=1,max_length=1000)

@app.get("/downtime")
def downtime(user=Depends(auth)):
    require(user,"admin","supervisor","engineer")
    as_of=now()
    start=(datetime.fromisoformat(as_of)-timedelta(hours=24)).isoformat()
    with db() as c:
        rows=c.execute("SELECT * FROM downtime WHERE ended_at IS NULL OR ended_at>? ORDER BY started_at DESC",(start,)).fetchall()
        events=[]
        totals={}
        for row in rows:
            e=dict(row)
            e["elapsed_seconds"]=seconds_between(e["started_at"],e["ended_at"] or as_of)
            e["window_seconds"]=seconds_between(max(start,e["started_at"]),min(as_of,e["ended_at"] or as_of))
            totals[e["line_key"]]=totals.get(e["line_key"],0)+e["window_seconds"]
            events.append(e)
        return {"as_of":as_of,"window_start":start,"total_line_seconds":sum(totals.values()),"stopped_lines":sum(e["ended_at"] is None for e in events),"events":events}

@app.post("/downtime/{event_id}/restart")
def restart_line(event_id:int,body:Restart,user=Depends(auth)):
    require(user,"admin","supervisor")
    if not body.note.strip():
        raise HTTPException(422,"Restart confirmation note required")
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        e=c.execute("SELECT * FROM downtime WHERE id=?",(event_id,)).fetchone()
        if e is None:
            raise HTTPException(404,"Downtime event not found")
        if e["ended_at"]:
            raise HTTPException(409,"Line restart already recorded")
        stamp=now()
        c.execute("UPDATE downtime SET ended_at=?,ended_by=?,restart_note=? WHERE id=?",(stamp,user["id"],body.note.strip(),event_id))
        audit(c,e["source_ticket"],user["id"],"LINE_RESTART_CONFIRMED")
        return {"id":event_id,"ended_at":stamp,"elapsed_seconds":seconds_between(e["started_at"],stamp)}

@app.post("/tickets",status_code=201)
def create_ticket(body:Ticket,user=Depends(auth)):
    require(user,"operator","supervisor","admin")
    ticket="LAR-"+datetime.now(timezone.utc).strftime("%Y%m%d")+"-"+secrets.token_hex(5).upper()
    priority={"STOPPED":1,"REDUCED":2,"RUNNING":3}[body.impact]
    if not line_key(body.line):
        raise HTTPException(422,"Line name required")
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        stamp=now()
        c.execute("INSERT INTO tickets(id,reporter,line,model,category,description,quantity,priority,impact,status,created_at) VALUES(?,?,?,?,?,?,?,?,?,'NEW',?)",(ticket,user["id"],body.line,body.model,body.category,body.description,body.quantity,priority,body.impact,stamp))
        audit(c,ticket,user["id"],"CREATED")
        if body.impact=="STOPPED":
            report_stoppage(c,get_ticket(c,ticket),user["id"],stamp)
        dispatch_queue(c,user["id"])
        return get_ticket(c,ticket)

@app.get("/engineers")
def engineers(user=Depends(auth)):
    with db() as c:
        rows=c.execute("""SELECT e.id, CASE WHEN t.id IS NOT NULL THEN 'BUSY' WHEN e.availability='AVAILABLE' AND (e.availability_at IS NULL OR e.availability_at < ?) THEN 'UNKNOWN' ELSE e.availability END AS availability,e.availability_at,t.id AS ticket,t.eta_minutes,t.started_at,t.line FROM employees e LEFT JOIN tickets t ON t.engineer=e.id AND t.status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS') WHERE e.role='engineer' ORDER BY e.id""",((datetime.now(timezone.utc)-timedelta(hours=1)).isoformat(),))
        as_of=now()
        result=[]
        for row in rows:
            e=dict(row)
            elapsed=seconds_between(e["started_at"],as_of) or 0
            e["remaining_repair_minutes"]=max(0,ceil((e["eta_minutes"]*60-elapsed)/60)) if e["ticket"] and e["eta_minutes"] is not None else None
            e["repair_estimate_overdue"]=bool(e["started_at"] and e["eta_minutes"] is not None and elapsed>e["eta_minutes"]*60)
            result.append(e)
        return result

@app.put("/availability")
def availability(body:Availability,user=Depends(auth)):
    require(user,"engineer")
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        c.execute("UPDATE employees SET availability=?,availability_at=? WHERE id=?",(body.status,now(),user["id"]))
        if body.status=="AVAILABLE":
            dispatch_queue(c,user["id"])
    return {"status":body.status}

@app.post("/tickets/{ticket}/assign")
def assign(ticket:str,body:Assignment,user=Depends(auth)):
    require(user,"admin","supervisor")
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        t=get_ticket(c,ticket)
        if t["status"] not in ("NEW","REOPENED"):
            raise HTTPException(409,"Ticket not assignable")
        engineer=c.execute("SELECT role,availability,availability_at FROM employees WHERE id=?",(body.engineer,)).fetchone()
        if not engineer or engineer["role"]!="engineer" or engineer["availability"]!="AVAILABLE" or not engineer["availability_at"] or engineer["availability_at"]<(datetime.now(timezone.utc)-timedelta(hours=1)).isoformat():
            raise HTTPException(409,"Engineer availability not confirmed within one hour")
        if c.execute("SELECT 1 FROM tickets WHERE engineer=? AND status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS')",(body.engineer,)).fetchone():
            raise HTTPException(409,"Engineer already busy")
        c.execute("UPDATE tickets SET engineer=?,eta_minutes=?,status='ASSIGNED',assigned_at=?,accepted_at=NULL,started_at=NULL,resolved_at=NULL,closed_at=NULL,solution=NULL WHERE id=?",(body.engineer,body.eta_minutes,now(),ticket))
        audit(c,ticket,user["id"],"ASSIGNED:"+body.engineer)
        return get_ticket(c,ticket)

@app.post("/tickets/{ticket}/transition")
def transition(ticket:str,body:Transition,user=Depends(auth)):
    rules={"accept":("ASSIGNED","ACCEPTED","accepted_at"),"start":("ACCEPTED","IN_PROGRESS","started_at"),"resolve":("IN_PROGRESS","RESOLVED","resolved_at"),"verify":("RESOLVED","CLOSED","closed_at"),"reopen":("CLOSED","REOPENED",None)}
    old,new,stamp=rules[body.action]
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        t=get_ticket(c,ticket)
        if body.action in ("accept","start","resolve"):
            require(user,"engineer")
            if t["engineer"]!=user["id"]:
                raise HTTPException(403,"Not assigned to this engineer")
        else:
            require(user,"supervisor","admin")
        if t["status"]!=old:
            raise HTTPException(409,"Invalid ticket transition")
        if body.action=="resolve" and not body.solution.strip():
            raise HTTPException(422,"Verified solution description required")
        if stamp:
            c.execute(f"UPDATE tickets SET status=?,{stamp}=? WHERE id=?",(new,now(),ticket))
        else:
            c.execute("UPDATE tickets SET status=?,engineer=NULL WHERE id=?",(new,ticket))
        if body.action=="resolve":
            c.execute("UPDATE tickets SET solution=? WHERE id=?",(body.solution,ticket))
        audit(c,ticket,user["id"],new)
        if new=="RESOLVED":
            dispatch_queue(c,user["id"])
        return get_ticket(c,ticket)

@app.get("/tickets/{ticket}/history")
def history(ticket:str,user=Depends(auth)):
    with db() as c:
        t=get_ticket(c,ticket)
        if user["role"]=="operator" and t["reporter"]!=user["id"]:
            raise HTTPException(403,"Permission denied")
        return [dict(r) for r in c.execute("SELECT * FROM history WHERE ticket=? ORDER BY id",(ticket,))]

class LarWorkbook(BaseModel):
    content_base64: str = Field(min_length=1,max_length=((MAX_BYTES+2)//3)*4)
    confirm_digest: str | None = Field(default=None,max_length=64)

def decode_lar(body):
    try:
        data=base64.b64decode(body.content_base64,validate=True)
        return parse_lar(data)
    except (ValueError,binascii.Error) as e:
        raise HTTPException(422,str(e))
    except Exception:
        raise HTTPException(422,"Unreadable XLSX workbook")

@app.post("/lar/import/preview")
def lar_preview(body:LarWorkbook,user=Depends(auth)):
    require(user,"admin")
    result=decode_lar(body)
    with db() as c:
        duplicate=bool(c.execute("SELECT 1 FROM lar_imports WHERE digest=?",(result["digest"],)).fetchone())
    return {"digest":result["digest"],"count":len(result["records"]),"warnings":result["warnings"],"sample":result["records"][:10],"already_imported":duplicate}

@app.post("/lar/import")
def lar_import(body:LarWorkbook,user=Depends(auth)):
    require(user,"admin")
    result=decode_lar(body)
    if body.confirm_digest!=result["digest"]:
        raise HTTPException(409,"Preview and confirm the exact workbook first")
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        if c.execute("SELECT 1 FROM lar_imports WHERE digest=?",(result["digest"],)).fetchone():
            raise HTTPException(409,"This workbook has already been imported")
        c.execute("INSERT INTO lar_imports VALUES(?,?,?,?)",(result["digest"],user["id"],now(),len(result["records"])))
        c.executemany("INSERT INTO lar_history(digest,sheet,source_row,record) VALUES(?,?,?,?)",
                      [(result["digest"],r["sheet"],r["row"],json.dumps(r,ensure_ascii=False)) for r in result["records"]])
    return {"imported":len(result["records"]),"digest":result["digest"]}

@app.get("/lar/export")
def lar_export(source:Literal["tickets","historical"]="tickets",user=Depends(auth)):
    require(user,"admin","supervisor")
    with db() as c:
        if source=="historical":
            records=[json.loads(r["record"]) for r in c.execute("SELECT record FROM lar_history ORDER BY id")]
        else:
            records=[{"serial":i,"date":r["created_at"],"line":r["line"],"model":r["model"],"issue":r["description"],"solution":r["solution"],"quantity":r["quantity"]} for i,r in enumerate(c.execute("SELECT * FROM tickets ORDER BY created_at"),1)]
    if len(records)>10000:
        raise HTTPException(413,"Export exceeds 10000 records; filtered exports are required")
    return Response(export_lar(records),media_type="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",headers={"Content-Disposition":'attachment; filename="LAR.xlsx"'})

@app.get("/reports/summary")
def report_summary(user=Depends(auth)):
    require(user,"admin","supervisor")
    with db() as c:
        counts=[dict(r) for r in c.execute("SELECT category,COUNT(*) AS count FROM tickets GROUP BY category ORDER BY count DESC,category")]
        statuses=[dict(r) for r in c.execute("SELECT status,COUNT(*) AS count FROM tickets GROUP BY status ORDER BY status")]
        durations=[seconds_between(r["started_at"],r["resolved_at"]) for r in c.execute("SELECT started_at,resolved_at FROM tickets WHERE status='CLOSED' AND started_at IS NOT NULL AND resolved_at IS NOT NULL")]
        history_count=c.execute("SELECT COUNT(*) FROM lar_history").fetchone()[0]
    return {"categories":counts,"statuses":statuses,"closed_repair_sample_count":len(durations),"mean_closed_repair_seconds":sum(durations)/len(durations) if durations else None,"historical_records":history_count}

init()
if __name__=="__main__":
    if len(sys.argv)!=4 or sys.argv[1]!="provision":
        raise SystemExit("Usage: python -m app provision EMPLOYEE_ID ROLE")
    provision(sys.argv[2],sys.argv[3],getpass.getpass("Password: "))
