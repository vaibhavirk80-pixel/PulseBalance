# PulseBalance# ⚡ PulseBalance — Java TCP Load Balancer

![Java](https://img.shields.io/badge/Java-21%2B-orange?logo=openjdk)
![Networking](https://img.shields.io/badge/Networking-TCP-blue)
![Architecture](https://img.shields.io/badge/Architecture-Layer%204-purple)
![License](https://img.shields.io/badge/License-MIT-green)

**PulseBalance** is a high-concurrency TCP Reverse Proxy and Load Balancer built using **Java 21** and its Virtual Threads API.

It distributes incoming client connections across multiple backend servers, monitors their availability, and redirects traffic when a server becomes unavailable.

🚀 The project demonstrates how real-world applications handle heavy traffic, distribute workloads, and maintain availability during server failures.

---

## 💡 Project Overview

Imagine hundreds of students trying to access their examination results at the same time. A single server may become overloaded, resulting in slow responses or service downtime.

**PulseBalance addresses this problem by:**

- Accepting incoming TCP connections through a single entry point.
- Distributing connections across multiple backend servers.
- Supporting Round Robin and Least Connections algorithms.
- Monitoring backend server health.
- Detecting unavailable servers and performing automatic failover.
- Providing an operations dashboard to visualize server health and traffic distribution.

## 🏗️ System Architecture

```mermaid
flowchart TD
    A[Client Requests / JMeter] --> B[PulseBalance TCP Proxy :8080]
    B --> C[Routing Engine]
    C --> D[Backend Alpha :9001]
    C --> E[Backend Beta :9002]
    C --> F[Backend Gamma :9003]
    G[Health Checker] -.-> D
    G -.-> E
    G -.-> F
    H[Operations Dashboard :9090] --> B
```

### 🔄 How It Works

1. **Client Connection:** Clients connect to PulseBalance through port `8080`.
2. **Server Selection:** The routing engine selects an available backend using the configured algorithm.
3. **TCP Forwarding:** The proxy establishes a separate TCP connection to the selected backend.
4. **Data Transfer:** Client and backend data are forwarded through bidirectional socket streams.
5. **Health Monitoring:** Background health checks monitor backend availability.
6. **Automatic Failover:** If a backend becomes unavailable, traffic is redirected to another healthy server.

## ✨ Key Features

- ⚖️ **Round Robin:** Distributes incoming connections sequentially across available servers.
- 🧠 **Least Connections:** Routes new connections to the backend with the fewest active connections.
- 💓 **Health Monitoring:** Periodically checks backend server availability.
- 🔁 **Automatic Failover:** Redirects traffic when a backend becomes unavailable.
- 🧵 **Virtual Threads:** Uses Java 21 Virtual Threads to support high-concurrency socket operations.
- 📊 **Operations Dashboard:** Visualizes backend health, traffic distribution, and system activity.
- 🧪 **Load Testing:** Supports performance testing using Apache JMeter.
- 🔍 **Packet Analysis:** Uses Wireshark to inspect TCP connections and network traffic.

## 🛠️ Technology Stack

| Technology | Purpose |
|---|---|
| Java 21 | Core implementation |
| ServerSocket & Socket | TCP communication |
| Virtual Threads | Concurrent connection handling |
| ExecutorService | Task execution |
| AtomicInteger | Thread-safe connection tracking |
| HTML, CSS & JavaScript | Dashboard frontend |
| Chart.js | Traffic visualization |
| Apache JMeter | Load testing |
| Wireshark & Npcap | Network packet analysis |

**External Java libraries:** None required.

## 🔌 Default Port Configuration

| Component | Port |
|---|---:|
| PulseBalance Proxy | `8080` |
| Backend Alpha | `9001` |
| Backend Beta | `9002` |
| Backend Gamma | `9003` |
| Operations Dashboard | `9090` |

## 📈 Testing & Performance Analysis

PulseBalance can be evaluated using:

- **Apache JMeter:** Simulate concurrent users and measure throughput, response time, and error rate.
- **Wireshark:** Capture TCP handshakes, backend connections, health-check probes, and connection resets.
- **Failover Testing:** Stop an individual backend and observe how the proxy handles subsequent connections.

Performance results should be documented using actual test runs.

## 🎯 Project Objective

The objective of PulseBalance is to demonstrate the practical implementation of **TCP reverse proxying, load distribution, concurrency, fault tolerance, and high availability** using core Java networking concepts.

It provides a simplified demonstration of how traffic-management systems help keep applications responsive during periods of high demand.

---

⭐ **PulseBalance — Distribute Traffic. Balance the Load. Keep Services Alive.**