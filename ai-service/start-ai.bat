@echo off
setlocal
if "%AI_SERVICE_PORT%"=="" set "AI_SERVICE_PORT=8100"
if "%HF_ENDPOINT%"=="" set "HF_ENDPOINT=https://hf-mirror.com"
"%~dp0.venv\Scripts\uvicorn.exe" app.main:app --host 127.0.0.1 --port %AI_SERVICE_PORT%
