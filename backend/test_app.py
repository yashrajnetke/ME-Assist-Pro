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
