# ME Assist Pro
Manufacturing Engineering Assistance System — v0.1.0 development baseline.

Kotlin/Compose Android client and FastAPI backend. Current scope: employee authentication, ticket creation, engineer availability, manual assignment, engineer acceptance/resolution, supervisor verification and audit history. No company records included.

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
Provisioning prompts for passwords (minimum 12 characters). Syntax is employee ID then lower-case role. Use distinct IDs. Database path: ME_DATABASE (defaults to me_assist.db). Deploy behind HTTPS before connecting Android. Local HTTP listener is for development only. Production security review, authentication rate limits, backup, deployment hardening and multi-plant permissions remain pending.

## Android
Open repository in Android Studio with JDK 17, SDK 35 and Gradle 8.9. Build :app:assembleDebug. Enter the HTTPS backend origin and provisioned credentials. Tokens are held in memory only. Debug APKs are not production releases.

## Tests
```sh
cd backend
python -m pip install -r requirements-dev.txt
python -m pytest -q
```
GitHub Actions is configured to test the backend and build the debug APK; check actual run results before claiming success.

## Status
Initial implementation. Automatic assignment, historical time prediction, push notifications, offline sync, Excel integration, production security review and device verification remain pending. Do not deploy to production until validated.
