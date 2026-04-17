# RetailHub — Enterprise Retail Store Operations Platform

> Full-stack retail application built with Angular 17, Java 17 Spring Boot 3 microservices, Azure AD (Entra ID) RBAC, AKS, Azure SQL, CosmosDB, Redis, Kafka, and Azure Service Bus.

---

## Project Structure

```
retailhub/
├── frontend/                    # Angular 17 SPA
│   └── src/
│       ├── app/
│       │   ├── core/            # Auth guard, JWT interceptor, models
│       │   └── features/        # Inventory, Scheduling, POS, Orders modules
│       └── environments/        # environment.ts (dev) + environment.prod.ts
│
├── backend/
│   ├── api-gateway/             # Spring Cloud Gateway — JWT validation + routing
│   ├── inventory-service/       # Inventory CRUD + Kafka producer (port 8081)
│   ├── scheduling-service/      # Shift management + Azure Service Bus (port 8082)
│   ├── pos-service/             # Sales dashboard + Redis cache (port 8083)
│   └── orders-service/          # Orders CRUD + Kafka consumer (port 8084)
│
├── k8s/
│   └── retailhub-k8s-manifests.yaml   # All K8s Deployments, Services, Ingress, HPA
│
└── .github/
    └── workflows/
        └── deploy.yml           # GitHub Actions CI/CD pipeline
```

---

## Roles & Permissions

| Feature             | Store Associate | Dept. Manager | Store Manager | Admin / IT |
|---------------------|:--------------:|:-------------:|:-------------:|:----------:|
| View Inventory      | ✅             | ✅            | ✅            | ✅         |
| Edit Inventory      | ❌             | ✅            | ✅            | ✅         |
| View Schedule       | ✅ (own)       | ✅            | ✅            | ✅         |
| Manage Schedules    | ❌             | ✅            | ✅            | ✅         |
| POS Dashboard       | ❌             | ❌            | ✅            | ✅         |
| Place/View Orders   | ✅             | ✅            | ✅            | ✅         |
| Process Returns     | ✅             | ✅            | ✅            | ✅         |
| Users & Roles       | ❌             | ❌            | ❌            | ✅         |
| Settings            | ❌             | ❌            | ❌            | ✅         |

---

## Running Locally

### Prerequisites
- Java 17+
- Maven 3.9+
- Node 18+ & Angular CLI 17
- Docker Desktop
- Azure CLI (for connecting to real Azure services)

### Option A: Full local (Docker Compose)

```bash
# Clone the repo
git clone https://github.com/YOUR_USERNAME/retailhub.git
cd retailhub

# Start infrastructure (SQL Server, Kafka, Redis)
docker-compose up -d

# Start each backend service (separate terminals)
cd backend/api-gateway      && mvn spring-boot:run
cd backend/inventory-service && mvn spring-boot:run
cd backend/scheduling-service && mvn spring-boot:run
cd backend/pos-service       && mvn spring-boot:run
cd backend/orders-service    && mvn spring-boot:run

# Start Angular frontend
cd frontend
npm install
ng serve
# → Open http://localhost:4200
```

### Option B: Frontend only (no backend needed)
```bash
# The frontend has mock data built in for demo purposes
cd frontend/src
# Open index.html directly in a browser — no build step needed
```

---

## Deploying to Production (AKS)

### One-time Azure setup
```bash
# 1. Create resource group
az group create --name retailhub-rg --location eastus

# 2. Create AKS cluster
az aks create \
  --resource-group retailhub-rg \
  --name retailhub-aks \
  --node-count 3 \
  --node-vm-size Standard_DS2_v2 \
  --enable-managed-identity \
  --attach-acr retailhubacr

# 3. Create Azure Container Registry
az acr create \
  --name retailhubacr \
  --resource-group retailhub-rg \
  --sku Basic

# 4. Create Azure SQL
az sql server create --name retailhub-sql --resource-group retailhub-rg \
  --location eastus --admin-user adminuser --admin-password YOUR_PASSWORD
az sql db create --server retailhub-sql --name retailhub --resource-group retailhub-rg

# 5. Create CosmosDB
az cosmosdb create --name retailhub-cosmos --resource-group retailhub-rg \
  --kind GlobalDocumentDB --default-consistency-level Session

# 6. Create Redis Cache
az redis create --name retailhub-cache --resource-group retailhub-rg \
  --location eastus --sku Basic --vm-size c0

# 7. Register GitHub Actions secrets (in your repo settings):
#    AZURE_CREDENTIALS   → service principal JSON (az ad sp create-for-rbac)
```

### Push to prod
```bash
# Simply push to main branch — GitHub Actions handles everything
git add .
git commit -m "feat: your feature"
git push origin main

# Watch the deployment at:
# https://github.com/YOUR_USERNAME/retailhub/actions
```

### What happens in production (step by step)
1. **GitHub Actions triggers** on push to `main`
2. **Java 17 build** — Maven compiles all 5 services and runs unit tests
3. **Docker build** — multi-stage build creates minimal JRE-only images (~80MB each)
4. **Push to ACR** — images tagged `:latest` pushed to `retailhubacr.azurecr.io`
5. **AKS deploy** — `kubectl apply` updates Deployments with new image
6. **Rolling rollout** — K8s replaces pods one at a time (zero downtime)
7. **Health check** — `kubectl rollout status` confirms all pods are ready
8. **Auto-rollback** — if any step fails, `kubectl rollout undo` reverts to last good state

---

## Azure AD (Entra ID) Setup

### App Registration
1. Go to Azure Portal → Entra ID → App Registrations → New Registration
2. Name: `RetailHub`
3. Redirect URI: `http://localhost:4200` (SPA)

### Create App Roles
In your app registration → App roles → Create each role:

| Role Value       | Display Name    | Description                    |
|-----------------|-----------------|--------------------------------|
| `STORE_ASSOCIATE` | Store Associate | Frontline staff, view-only inventory |
| `DEPT_MANAGER`  | Dept. Manager   | Department-level edit access   |
| `STORE_MANAGER` | Store Manager   | Full store access incl. POS    |
| `ADMIN`         | Admin / IT      | Full system access             |

### Assign roles to users
Entra ID → Enterprise Applications → RetailHub → Users and groups → Add user → Select role

---

## Tech Stack Decisions (Why Each Choice)

| Component | Choice | Why NOT the alternative |
|-----------|--------|------------------------|
| Frontend | Angular 17 | Opinionated structure, `CanActivate` guards, lazy modules per role. React would require wiring this manually. |
| Backend | Spring Boot 3 + Java 17 | Enterprise standard, Spring Security JWT, Project Loom virtual threads, familiar ecosystem. |
| Auth | Azure AD / Entra ID | MSAL.js for Angular, JWT claims carry role info. No separate auth DB. |
| Gateway | Spring Cloud Gateway | Reactive (WebFlux), integrates with Spring Security, forwards JWT claims as headers. |
| Inventory DB | Azure SQL | Transactional, relational, ACID. Stock levels and shifts need joins and rollbacks. |
| Orders/POS DB | CosmosDB | High write throughput, schema-flexible, partitioned by storeId for scale. |
| Cache | Azure Redis | Sub-millisecond dashboard reads. POS dashboard served from cache not DB. |
| Async | Kafka + Service Bus | Kafka for high-volume POS event streaming. Service Bus for guaranteed shift notifications. |
| Container | AKS | Managed Kubernetes, integrates with ACR, Entra ID, Azure Monitor out of the box. |
| CI/CD | GitHub Actions | Native GitHub integration, Azure connectors available, free for public repos. |
