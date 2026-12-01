# ME Assist Pro
Manufacturing Engineering Assistance System — v0.1.0 development baseline.

Android client (Kotlin/Compose) and FastAPI backend. Current scope: employee authentication, ticket creation, engineer availability, manager assignment, engineer acceptance/resolution, supervisor verification and audit history. No company records are included.

## Backend
Python 3.11+:
```sh
cd backend
python -m pip install -r requirements.txt
python -m app provision ADMIN admin
python -m app provision OPERATOR operator
python -m app provision ENGINEER engineer
python -m app provision SUPERVISOR supervisor
uvicorn app:app --host 127.0.0.1 --port 8000
```
Provisioning prompts for a password. Use distinct employee IDs. Database path: ME_DATABASE (defaults to me_assist.db). Deploy behind HTTPS before connecting Android. The local HTTP listener is for development only; no public exposure without TLS, access controls and operational security review.

## Android
Open repository in Android Studio with JDK 17, SDK 35 and Gradle 8.9. Build :app:assembleDebug. Enter the HTTPS backend origin and provisioned credentials in the application. Tokens are held in memory only.

## Status
Initial source implementation; build and integration verification pending. Manual assignment first; automatic assignment, historical time prediction, live push, offline sync, Excel import/export and production security review remain pending. Do not deploy to production until validated.
