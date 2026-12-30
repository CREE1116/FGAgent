@echo off
setlocal
cd /d "%~dp0"

echo ============================================================================
echo   Laplace & Sheba - Autonomous Infinite Training (Windows CUDA + Tailscale)
echo ============================================================================

REM 1. Launch live web monitoring board on 0.0.0.0:8780 (accessible via Tailscale IP)
start "Laplace-Monitor-8780" cmd /k ".venv\Scripts\python.exe -m laplace.monitor --host 0.0.0.0 --port 8780"
echo [OK] Monitoring board started on http://<TAILSCALE_IP>:8780

REM 2. Run infinite autonomous GRPO with auto-restart on unexpected crash
:LOOP
echo [%DATE% %TIME%] Starting train_infinite (auto-resumes from infinite_latest.pt)...
.venv\Scripts\python.exe -m laplace.train_infinite ^
    --name infinite ^
    --groups 64 ^
    --group-size 4 ^
    --eval-every 10 ^
    --distill-every 25 ^
    --eval-battles 512 ^
    --threads 16
echo [%DATE% %TIME%] Process exited with code %ERRORLEVEL%. Restarting in 10s (Ctrl+C to stop)...
timeout /t 10 /nobreak >nul
goto LOOP
