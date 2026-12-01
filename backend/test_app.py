import os
import tempfile
import atexit

tmp = tempfile.TemporaryDirectory()
atexit.register(tmp.cleanup)
os.environ["ME_DATABASE"] = os.path.join(tmp.name, "test.db")

from fastapi.testclient import TestClient
from app import app, provision

def test_ticket_lifecycle():
    client = TestClient(app)
    headers = {}
    for role in ("admin","operator","engineer","supervisor"):
        provision(role,role,"Test-only-password-123")
        response = client.post("/login",json={"employee":role,"password":"Test-only-password-123"})
        assert response.status_code == 200, response.text
        headers[role] = {"Authorization":"Bearer "+response.json()["token"]}
    assert client.get("/tickets").status_code == 401
    assert client.post("/login",json={"employee":"operator","password":"wrong"}).status_code == 401
    assert client.put("/availability",headers=headers["engineer"],json={"status":"AVAILABLE"}).status_code == 200
    payload={"line":"Line 1","model":"Generic","category":"Testing","description":"Test station failure","quantity":3,"impact":"STOPPED"}
    response=client.post("/tickets",headers=headers["operator"],json=payload)
    assert response.status_code==201,response.text
    t=response.json()
    assert t["priority"]==1
    url="/tickets/"+t["id"]
    assignment={"engineer":"engineer","eta_minutes":15}
    assert client.post(url+"/assign",headers=headers["operator"],json=assignment).status_code==403
    assert client.post(url+"/assign",headers=headers["admin"],json=assignment).status_code==200
    second=client.post("/tickets",headers=headers["operator"],json=payload).json()
    assert client.post("/tickets/"+second["id"]+"/assign",headers=headers["admin"],json=assignment).status_code==409
    assert client.get("/engineers",headers=headers["operator"]).json()[0]["availability"]=="BUSY"
    for action in ("accept","start"):
        assert client.post(url+"/transition",headers=headers["engineer"],json={"action":action}).status_code==200
    assert client.post(url+"/transition",headers=headers["engineer"],json={"action":"resolve"}).status_code==422
    assert client.post(url+"/transition",headers=headers["engineer"],json={"action":"resolve","solution":"Replaced failed test fixture"}).status_code==200
    assert client.post(url+"/transition",headers=headers["operator"],json={"action":"verify"}).status_code==403
    closed=client.post(url+"/transition",headers=headers["supervisor"],json={"action":"verify"})
    assert closed.status_code==200 and closed.json()["status"]=="CLOSED"
    history=client.get(url+"/history",headers=headers["admin"]).json()
    assert [x["action"] for x in history]==["CREATED","ASSIGNED:engineer","ACCEPTED","IN_PROGRESS","RESOLVED","CLOSED"]
    assert client.post(url+"/transition",headers=headers["supervisor"],json={"action":"reopen"}).json()["status"]=="REOPENED"

def test_automatic_dispatch():
    client=TestClient(app)
    headers={}
    for employee,role in (("auto_admin","admin"),("auto_operator","operator"),("auto_engineer","engineer")):
        provision(employee,role,"Test-only-password-123")
        r=client.post("/login",json={"employee":employee,"password":"Test-only-password-123"})
        headers[role]={"Authorization":"Bearer "+r.json()["token"]}
    assert client.put("/engineers/auto_engineer/skills",headers=headers["operator"],json={"categories":["Network"]}).status_code==403
    assert client.put("/engineers/auto_engineer/skills",headers=headers["admin"],json={"categories":["Network"]}).status_code==200
    assert client.put("/category-targets/Network",headers=headers["admin"],json={"eta_minutes":25}).status_code==200
    payload={"line":"Line 2","model":"Generic","category":"Network","description":"Generic test issue","quantity":1,"impact":"RUNNING"}
    low=client.post("/tickets",headers=headers["operator"],json=payload).json()
    high=client.post("/tickets",headers=headers["operator"],json={**payload,"impact":"STOPPED"}).json()
    assert low["status"]==high["status"]=="NEW"
    assert client.put("/availability",headers=headers["engineer"],json={"status":"AVAILABLE"}).status_code==200
    tickets={x["id"]:x for x in client.get("/tickets",headers=headers["operator"]).json()}
    assert tickets[high["id"]]["status"]=="ASSIGNED"
    assert tickets[high["id"]]["engineer"]=="auto_engineer"
    assert tickets[high["id"]]["eta_minutes"]==25
    assert tickets[low["id"]]["status"]=="NEW"

def test_ticket_timing_metrics():
    from app import ticket_metrics
    t={"status":"IN_PROGRESS","created_at":"2026-01-01T09:00:00+00:00","assigned_at":"2026-01-01T09:01:00+00:00","accepted_at":"2026-01-01T09:02:00+00:00","started_at":"2026-01-01T09:05:00+00:00","resolved_at":None,"closed_at":None,"eta_minutes":15}
    m=ticket_metrics(t,"2026-01-01T09:15:30+00:00")
    assert m["response_seconds"]==60
    assert m["repair_elapsed_seconds"]==630
    assert m["remaining_repair_minutes"]==5
    assert m["open_age_seconds"]==930
    assert not m["repair_estimate_overdue"]
    overdue=ticket_metrics(t,"2026-01-01T09:21:00+00:00")
    assert overdue["remaining_repair_minutes"]==0 and overdue["repair_estimate_overdue"]
    queued=ticket_metrics({**t,"status":"NEW","assigned_at":None,"accepted_at":None,"started_at":None,"eta_minutes":None},"2026-01-01T09:21:00+00:00")
    assert queued["remaining_repair_minutes"] is None and queued["repair_elapsed_seconds"] is None

def test_line_downtime():
    client=TestClient(app)
    headers={}
    for role in ("operator","supervisor","engineer"):
        employee="downtime_"+role
        provision(employee,role,"Test-only-password-123")
        r=client.post("/login",json={"employee":employee,"password":"Test-only-password-123"})
        assert r.status_code==200
        headers[role]={"Authorization":"Bearer "+r.json()["token"]}
    payload={"line":"Downtime Test Line","model":"Generic","category":"Test category","description":"Stopped","quantity":1,"impact":"STOPPED"}
    assert client.post("/tickets",headers=headers["operator"],json=payload).status_code==201
    assert client.post("/tickets",headers=headers["operator"],json={**payload,"line":" downtime  test LINE "}).status_code==201
    assert client.get("/downtime",headers=headers["operator"]).status_code==403
    events=client.get("/downtime",headers=headers["supervisor"]).json()["events"]
    matches=[e for e in events if e["line_key"]=="downtime test line"]
    assert len(matches)==1 and matches[0]["ended_at"] is None
    path="/downtime/"+str(matches[0]["id"])+"/restart"
    assert client.post(path,headers=headers["engineer"],json={"note":"running"}).status_code==403
    assert client.post(path,headers=headers["supervisor"],json={"note":"  "}).status_code==422
    assert client.post(path,headers=headers["supervisor"],json={"note":"Production running verified"}).status_code==200
    assert client.post(path,headers=headers["supervisor"],json={"note":"again"}).status_code==409
    assert client.post("/tickets",headers=headers["operator"],json=payload).status_code==201
    matches=[e for e in client.get("/downtime",headers=headers["supervisor"]).json()["events"] if e["line_key"]=="downtime test line"]
    assert len(matches)==2 and sum(e["ended_at"] is None for e in matches)==1

def test_lar_import_export():
    from openpyxl import Workbook,load_workbook
    from io import BytesIO
    import base64
    client=TestClient(app)
    provision("lar_admin","admin","Test-only-password-123")
    token=client.post("/login",json={"employee":"lar_admin","password":"Test-only-password-123"}).json()["token"]
    h={"Authorization":"Bearer "+token}
    wb=Workbook(); ws=wb.active; ws.title="Older"
    ws.append(["Generic title"]); ws.append(["SR NO","LINE ISSUE","SOLUTION","NOS "])
    ws.append([1,"=generic issue","Generic fix",3])
    ws["B3"].data_type="s"
    ws=wb.create_sheet("Newer")
    ws.append(["SR NO","Date","line no / Dept","model","LINE ISSUE","SOLUTION","NOS "])
    ws.append([2,"2026-01-01","Line 1","Generic","Example","Resolved",1])
    buf=BytesIO(); wb.save(buf)
    body={"content_base64":base64.b64encode(buf.getvalue()).decode()}
    assert client.post("/lar/import/preview",json=body).status_code==401
    preview=client.post("/lar/import/preview",headers=h,json=body)
    assert preview.status_code==200,preview.text
    result=preview.json()
    assert result["count"]==2 and result["sample"][0]["date"] is None
    assert result["sample"][0]["line"] is None
    assert client.post("/lar/import",headers=h,json=body).status_code==409
    body["confirm_digest"]=result["digest"]
    assert client.post("/lar/import",headers=h,json=body).json()["imported"]==2
    assert client.post("/lar/import",headers=h,json=body).status_code==409
    response=client.get("/lar/export?source=historical",headers=h)
    assert response.status_code==200
    exported=load_workbook(BytesIO(response.content))
    assert exported.active["E2"].value=="=generic issue" and exported.active["E2"].data_type=="s"
    assert client.get("/reports/summary",headers=h).json()["historical_records"]>=2


def test_logout_revokes_session():
    client=TestClient(app)
    provision("logout_test","operator","Test-only-password-123")
    token=client.post("/login",json={"employee":"logout_test","password":"Test-only-password-123"}).json()["token"]
    h={"Authorization":"Bearer "+token}
    assert client.get("/tickets",headers=h).status_code==200
    assert client.post("/logout",headers=h).status_code==204
    assert client.get("/tickets",headers=h).status_code==401
