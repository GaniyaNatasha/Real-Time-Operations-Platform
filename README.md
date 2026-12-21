# Real-Time Operations Platform

A platform for monitoring a fleet of devices in real time: devices send events (even after being offline), operators define rules, rules raise de-duplicated incidents, operators are notified, and a live dashboard shows everything.

| Component | Details |
| :--- | :--- |
| Live dashboard | https://real-time-operations-platform.vercel.app |
| Backend API | https://real-time-operations-platform.onrender.com (health: `/actuator/health`) |
| Stack | Spring Boot 3 (Java 21) · MySQL-compatible DB (TiDB Cloud) · React + Vite · Server-Sent Events · Python device simulator |
