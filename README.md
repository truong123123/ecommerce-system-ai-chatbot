# Ecommerce System AI Chatbot Platform

Ecommerce System AI Chatbot is a full-stack, production-grade e-commerce application designed for authentic tech and electronics retail. The project features an Apple-inspired minimal frontend built with Next.js 14, a robust Java 17 Spring Boot backend microservice layer, relational SQL database migrations, and a floating AI Assistant widget.

---

## Table of Contents

1. [Architecture Overview](#architecture-overview)
2. [Technology Stack](#technology-stack)
3. [Repository Structure](#repository-structure)
4. [Key Features](#key-features)
5. [Prerequisites](#prerequisites)
6. [Getting Started](#getting-started)
   - [Option A: Docker Compose (Recommended)](#option-a-docker-compose-recommended)
   - [Option B: Manual Development Setup](#option-b-manual-development-setup)
7. [API Endpoints Reference](#api-endpoints-reference)
8. [Database Schema & Migrations](#database-schema--migrations)
9. [Security Implementation](#security-implementation)
10. [Quyền riêng tư của chatbot](#quyền-riêng-tư-của-chatbot-ai-chatbot-privacy--compliance)
11. [License](#license)

---

## Architecture Overview

The system follows a multi-tier decoupled architecture:

```
+-------------------------------------------------------------------+
|                        Client Layer                               |
|          Next.js 14+ App Router (React 18, TypeScript)             |
+-------------------------------------------------------------------+
                                  |
                                  | HTTPS / REST API
                                  v
+-------------------------------------------------------------------+
|                        API Gateway / Security                     |
|           Spring Security + JWT Token Filter (Java 17)            |
+-------------------------------------------------------------------+
                                  |
                                  |
          +-----------------------+-----------------------+
          |                                               |
          v                                               v
+-----------------------------------+   +-----------------------------------+
|         Business Logic            |   |          Payment Gateways         |
| Spring Boot Controllers & Services|   |     VNPay Payment Integration     |
+-----------------------------------+   +-----------------------------------+
          |                                               |
          v                                               v
+-----------------------------------+   +-----------------------------------+
|          Data Storage             |   |            Caching                |
|     PostgreSQL 17 Database        |   |         Redis Server 7.0          |
+-----------------------------------+   +-----------------------------------+
```

---

## Technology Stack

### Frontend
- **Framework**: Next.js 14 (App Router)
- **Language**: TypeScript 5.3
- **State Management**: Zustand
- **HTTP Client**: Axios
- **Icons**: Lucide React / SVG Vectors
- **Styling**: CSS Modules / Custom Design Tokens

### Backend
- **Framework**: Spring Boot 3.2 (Java 17)
- **Security**: Spring Security 6.x, JWT (JSON Web Tokens), BCrypt Password Hashing
- **Data Access**: Spring Data JPA, Hibernate ORM
- **Database Migrations**: Flyway DB
- **API Documentation**: SpringDoc OpenAPI / Swagger UI

### Infrastructure & Database
- **Primary Database**: PostgreSQL 17 (postgres:17-alpine)
- **In-Memory Cache**: Redis 7.0
- **Containerization**: Docker & Docker Compose

---

## Repository Structure

```
ecommerce-system-ai-chatbot/
├── frontend/                     # Next.js 14+ App Router Frontend
│   ├── public/                   # Static assets & SVG icons
│   ├── src/
│   │   ├── app/                  # Application Routes & Pages
│   │   ├── components/           # UI Atoms, Layouts & AI Assistant Widget
│   │   ├── services/             # Axios API Service Modules
│   │   ├── store/                # Zustand State Stores
│   │   ├── types/                # TypeScript Interfaces & Models
│   │   └── middleware.ts         # Route Guard Middleware for authentication
│   ├── Dockerfile                # Multi-stage Next.js Docker Build
│   ├── package.json              # Frontend Dependencies
│   └── tsconfig.json             # TypeScript Compiler Configuration
│
├── backend/                      # Java 17 Spring Boot Backend
│   ├── src/main/java/com/store/  # Enterprise Package Hierarchy
│   │   ├── config/               # Security & CORS Configurations
│   │   ├── controller/           # REST API Controllers
│   │   ├── dto/                  # Data Transfer Objects
│   │   ├── entity/               # JPA ORM Entities
│   │   ├── payment/              # VNPay Integration Service (MoMo chưa tích hợp)
│   │   ├── repository/           # Data Access Repositories
│   │   ├── security/             # JWT Authentication Provider & Filters
│   │   └── service/              # Core Business Logic Services
│   ├── src/main/resources/       # Application Properties & YML Configs
│   ├── Dockerfile                # Multi-stage Maven/Java Docker Build
│   └── pom.xml                   # Maven Build Manifest
│
├── database/                     # SQL Migrations & Seed Data
│   ├── migrations/               # V1__init_schema.sql (3NF Relational Tables)
│   └── seed/                     # V2__seed_data.sql (Seed Product Datasets)
│
├── docs/                         # System Documentation
│   ├── ERD/                      # Entity Relationship Diagram (Mermaid)
│   └── architecture/             # System Architecture Specifications
│
├── docker-compose.yml            # Multi-container Orchestration Config
├── README.md                     # Project Documentation
└── .env.example                  # Environment Variables Template
```

---

## Key Features

- **Apple-Inspired Minimalist UI**: Clean design system with typography, smooth card animations, and responsive layout.
- **AI Chatbox Assistant**: Floating AI Assistant widget capable of processing customer queries regarding product specifications, pricing, and order status.
- **Route Guard Protection**: Next.js middleware protecting private routes (`/account`, `/checkout`) against unauthenticated access.
- **Stateless Authentication**: JWT-based session management integrated with Spring Security.
- **Payment Gateway**: Integrated **VNPay** Sandbox/Production payment flow (create payment URL, IPN callback with idempotency, 2-step refund workflow). MoMo currently exists only as a `PaymentMethod` enum/UI placeholder and is not integrated.
- **Database Versioning**: Flyway SQL migration scripts ensuring relational integrity across development and production environments.

---

## Prerequisites

Ensure the following tools are installed on your environment before starting:

- **Node.js**: v22.12.0 or higher (recommended LTS; required by Vite 8 / Vitest 5)
- **Java Development Kit (JDK)**: Version 17 or higher
- **Maven**: Version 3.8 or higher (or use Maven Wrapper)
- **Docker Desktop**: Version 24.0 or higher (for containerized setup)

---

## Getting Started

### Option A: Docker Compose (Recommended)

1. Clone the repository:
   ```bash
   git clone https://github.com/truong123123/ecommerce-system-ai-chatbot.git
   cd ecommerce-system-ai-chatbot
   ```

2. Copy the environment variables template:
   ```bash
   cp .env.example .env
   ```

3. Launch all services using Docker Compose:
   ```bash
   docker-compose up --build -d
   ```

4. Access the application:
   - **Frontend Application**: `http://localhost:3000`
   - **Backend REST API**: `http://localhost:8080/api/v1`
   - **Actuator Health Check**: `http://localhost:8080/api/v1/actuator/health`
   - **Swagger API Specs**: `http://localhost:8080/swagger-ui.html`

> [!IMPORTANT]
> **Lưu ý về biến môi trường Frontend (Next.js)**:
> Các biến `NEXT_PUBLIC_API_URL` và `BACKEND_INTERNAL_URL` được Next.js đóng đinh (bake) vào mã nguồn client bundle tại **thời điểm build** thông qua `build.args` trong `docker-compose.yml` và `ARG/ENV` trong `frontend/Dockerfile`. Khi thay đổi URL trỏ tới backend, cần build lại image (`docker compose build frontend` hoặc `docker compose up --build -d`).
>
> **Xung đột cổng PostgreSQL host (`POSTGRES_PORT`)**:
> Nếu máy tính đã có PostgreSQL cục bộ đang lắng nghe trên cổng `5432`, Docker compose cho phép cấu hình `POSTGRES_PORT=5433` trong file `.env` (mặc định ánh xạ `127.0.0.1:5433:5432`). Các container trong mạng nội bộ Docker (`store_network`) vẫn kết nối tới PostgreSQL container qua cổng 5432 chuẩn mà không bị xung đột.
>
> **Tương thích Testcontainers với Docker Engine 29+**:
> Docker Engine 29.4.0+ áp đặt chính sách yêu cầu API version tối thiểu là `1.40`. Để kiểm thử Testcontainers chạy mượt mà (`Skipped: 0`):
> 1. Toàn bộ dependency Testcontainers trong `backend/pom.xml` đã được nâng cấp đồng bộ lên phiên bản **`1.20.2`** (`testcontainers`, `junit-jupiter`, `postgresql`).
> 2. Nếu môi trường Docker client trên máy trạm trả về lỗi `Status 400 Bad Request (API version is too old)`, cần bổ sung cấu hình `api.version=1.44` vào file `~/.docker-java.properties` (hoặc đặt biến môi trường hệ thống `DOCKER_API_VERSION=1.44`).

---

### Option B: Manual Development Setup

#### 1. Backend Setup
```bash
cd backend
./mvnw clean install
./mvnw spring-boot:run
```

#### 2. Frontend Setup
```bash
cd frontend
npm install
npm run dev
```

---

## API Endpoints Reference

| HTTP Method | Endpoint | Description | Access |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/auth/register` | Register new user account | Public |
| `POST` | `/api/v1/auth/login` | Authenticate user and issue JWT | Public |
| `GET` | `/api/v1/products` | Retrieve catalog products with filters | Public |
| `GET` | `/api/v1/products/{id}` | Retrieve product details | Public |
| `POST` | `/api/v1/orders` | Create new customer order | Authenticated |
| `POST` | `/api/v1/payment/vnpay` | Generate VNPay payment URL | Authenticated |
| `POST` | `/api/v1/chat` | AI Assistant with LLM Tool-Calling (Catalog, Stock, Orders, Policies) | Public / Optional Auth |


---

## Database Setup & Migrations

> [!IMPORTANT]
> **Cơ sở dữ liệu phát triển (`store_dev`)**:
> Tuyệt đối KHÔNG chạy backend mới trên cơ sở dữ liệu cũ `LNT_Doantotnghiep` (vốn có lịch sử Flyway cũ V3-V9). Môi trường phát triển chuẩn sử dụng database sạch `store_dev`.
> Khi backend khởi động, Flyway sẽ tự động thực thi:
> - `V1__baseline_schema.sql`: Khởi tạo toàn bộ bảng, quan hệ, kiểu ENUM và schema chuẩn.
> - `V2__hash_legacy_passwords.sql`: Băm bảo mật mật khẩu legacy plaintext sang BCrypt và khóa tài khoản guest.
> - `V3__chat_messages.sql`: Bảng lưu lịch sử hội thoại chatbot AI (`chat_messages`).
> - `V4__add_fulfillment_hold_order_status.sql`: Bổ sung trạng thái `fulfillment_hold` cho đơn đã thu tiền nhưng không đủ kho.
> - `V5__fix_order_totals_refunds_and_reporting_views.sql`: Sửa trigger tính tổng đơn hàng, thêm bảng `payment_refunds` và cập nhật các view báo cáo.

### 1. Khởi tạo Database mới (`store_dev`)
Tạo cơ sở dữ liệu trên PostgreSQL server:
```bash
# Sử dụng psql:
psql -U postgres -c "CREATE DATABASE store_dev;"
```

### 2. Chạy Backend để Flyway tự động tạo Schema
Khi khởi chạy backend với profile `dev` hoặc cấu hình trỏ tới `store_dev`, Flyway sẽ tự động tạo bảng:
```bash
cd backend
./mvnw spring-boot:run
```

### 3. Nạp dữ liệu cấu hình ban đầu (`db/seed/reference_data.sql`)
Sau khi Flyway đã tạo xong schema, chạy script nạp dữ liệu danh mục, thương hiệu và cấu hình ban đầu:
- **Trên Windows (PowerShell)**:
  ```powershell
  .\scripts\seed-dev.ps1
  ```
- **Trên Linux / macOS (Bash)**:
  ```bash
  ./scripts/seed-dev.sh
  ```
- **Hoặc nạp trực tiếp bằng psql**:
  ```bash
  psql -U postgres -d store_dev -f db/seed/reference_data.sql
  ```

### 4. Kiểm thử tích hợp với Testcontainers
Các test tích hợp cơ sở dữ liệu (`FlywayAndLegacyPasswordMigrationTest` và `ReviewConcurrencyIntegrationTest`):
- Sử dụng **Testcontainers** với image `postgres:17-alpine` độc lập và cấu hình `@Testcontainers(disabledWithoutDocker = true)`.
- **Khi Docker Desktop / Docker daemon đang chạy**: Testcontainers sẽ tự động khởi tạo container PostgreSQL cô lập, kiểm thử migration Flyway và đồng thời kiểm tra tính tương tranh, sau đó giải phóng container.
- **Khi Docker daemon không chạy**: Test suite sẽ tự động bỏ qua (skip) các test này mà không làm gián đoạn hoặc thất bại quá trình build (`./mvnw test`).

### 5. Cấu hình biến môi trường (`.env`)
Sao chép `.env.example` thành `.env` và cung cấp thông tin kết nối thực tế:
```bash
cp .env.example .env
```
Cấu hình mẫu cho môi trường phát triển:
```properties
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/store_dev
SPRING_DATASOURCE_USERNAME=postgres
SPRING_DATASOURCE_PASSWORD=your_db_password
SPRING_JPA_SHOW_SQL=false
```

### 6. Development & Database Utility Scripts

Dự án cung cấp bộ công cụ script phục vụ kiểm thử và thao tác cơ sở dữ liệu thuận tiện trong quá trình phát triển:

#### A. Scripts kiểm thử phát triển (`scripts/dev-tests/`)
- **Kiểm tra số lượng bản ghi CSDL**:
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\scripts\dev-tests\check_db_count.ps1
  ```
- **Kiểm thử tích hợp các Module API (Wishlist, Review, Comparison, Cart, v.v.)**:
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\scripts\dev-tests\integration_test.ps1
  ```
- **Kiểm thử luồng nghiệp vụ đánh giá sản phẩm (Reviews)**:
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\scripts\dev-tests\test_reviews.ps1
  ```
- **Kiểm thử giao diện tự động trên trình duyệt Chrome (Puppeteer)**:
  ```bash
  cd scripts/dev-tests
  npm install
  node test_browser_acceptance.js
  ```

*Biến môi trường hỗ trợ*: `API_BASE_URL` (mặc định `http://localhost:8080/api/v1`), `PGPASSWORD`, `TEST_CUST_EMAIL`, `TEST_ADMIN_EMAIL`. Chi tiết xem tại `scripts/dev-tests/README.md`.

#### B. Công cụ cơ sở dữ liệu (`scripts/db-tools/`)
- **Kiểm tra bảng, views và dữ liệu ưu đãi nhanh qua `db-tools.bat`**:
  ```cmd
  scripts\db-tools\db-tools.bat tables      # Liệt kê toàn bộ bảng
  scripts\db-tools\db-tools.bat views       # Liệt kê toàn bộ views
  scripts\db-tools\db-tools.bat promo       # Xem dữ liệu ưu đãi, trả góp, membership
  scripts\db-tools\db-tools.bat describe    # Xem cấu trúc các bảng ưu đãi
  ```
*Biến môi trường hỗ trợ*: `PGDATABASE`, `PGUSER`, `PGPASSWORD`, `PSQL_PATH`. Chi tiết xem tại `scripts/db-tools/README.md`.

---

## Security Implementation

- **Password Hashing**: BCrypt hashing with configurable work factor.
- **JWT Authentication**: Short-lived access tokens signed via HMAC SHA-256 keys.
- **CORS Policy**: Configured to restrict origin requests exclusively to approved frontend domains.

### Demo VNPay Sandbox với Docker & `ngrok`
1. Chạy `docker compose up --build -d` (các biến `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET`, `VNPAY_PAY_URL`, `VNPAY_RETURN_URL` đã được truyền vào container `backend`).
2. Mở tunnel công khai cho backend: `ngrok http 8080`.
3. Khai báo **IPN URL** trên VNPay Sandbox: `https://<ngrok-domain>/api/v1/payment/callback/vnpay` (VNPay không gọi trực tiếp được vào `localhost`).
4. Sau khi thanh toán, VNPay redirect về `VNPAY_RETURN_URL?orderCode=ORD-...&txnRef=VNP_...`; trang `/checkout/success` gọi `GET /api/v1/account/orders/by-code/{orderCode}` và tự polling cho tới khi IPN cập nhật trạng thái đơn.

### Checklist Bảo mật trước khi chia sẻ / nộp đồ án
- Loại bỏ `.env`, `frontend/.env.local` và thư mục `backup/` khỏi file nén `.rar`/`.zip`.
- Xoay vòng (rotate) Gemini API key, mật khẩu DB/Redis, `JWT_SECRET`, và **tạo mới `CLOUDINARY_API_SECRET`** (vì lịch sử Git cũ còn lưu secret viết cứng trước khi chuyển sang biến môi trường).

---

## Quyền riêng tư của chatbot (AI Chatbot Privacy & Compliance)

Để bảo vệ thông tin cá nhân và đảm bảo an toàn dữ liệu người dùng khi tương tác với Trợ lý AI (Google Gemini), hệ thống tuân thủ các quy định bảo mật:

1. **Dữ liệu được lưu trữ**:
   - Chỉ lưu trữ nội dung tin nhắn dạng văn bản trao đổi giữa người dùng và trợ lý AI trong bảng `chat_messages` nhằm phục vụ việc duy trì ngữ cảnh phiên hội thoại (tối đa 10 lượt gần nhất theo `session_id`).
   - Tuyệt đối **KHÔNG lưu trữ payload chi tiết đơn hàng** (danh sách món, giá tiền, địa chỉ, SĐT người nhận) trả về từ tool `get_order_status` vào cơ sở dữ liệu: hệ thống chỉ ghi nhận tên tool đã gọi mà không lưu nội dung trả về.
2. **Che dữ liệu cá nhân (PII Masking)**:
   - Trước khi lưu vào bảng `chat_messages`, hệ thống tự động làm mờ thông tin cá nhân:
     - Số điện thoại (`0xxxxxxxxx`, `+84...`) được thay thế bằng `[SĐT]`.
     - Địa chỉ email được thay thế bằng `[EMAIL]`.
   - Nội dung gốc chỉ được sử dụng tạm thời trong bộ nhớ của tiến trình xử lý request để gửi tới LLM.
3. **Ẩn danh hóa địa chỉ IP**:
   - Địa chỉ IP client không bao giờ được lưu dạng thô (plain text). Hệ thống băm địa chỉ IP bằng SHA-256 (`ip_hash`) trước khi lưu nhằm mục đích kiểm soát hạn mức tần suất (Rate Limiting) và chống tấn công brute-force.
4. **Thời hạn lưu trữ và tự động dọn dẹp**:
   - Dữ liệu hội thoại được lưu trữ tối đa trong **30 ngày** (cấu hình qua biến môi trường `CHAT_LOG_RETENTION_DAYS`).
   - Tác vụ định kỳ tự động (`ChatLogRetentionScheduler`) chạy hàng ngày lúc 03:00 sáng để xóa sạch các bản ghi `chat_messages` cũ hơn số ngày cấu hình.
5. **Lưu ý về gói dịch vụ LLM (Google AI Studio Free Tier)**:
   - Khi sử dụng gói miễn phí của Google Gemini (Google AI Studio Free Tier), dữ liệu gửi lên API có thể được bên thứ ba sử dụng để cải thiện sản phẩm theo điều khoản của nhà cung cấp.
   - **Khuyến cáo người dùng**: Tuyệt đối không nhập mật khẩu, mã OTP, số thẻ ngân hàng hoặc các dữ liệu bí mật cá nhân vào khung trò chuyện.

---

## License

This project is licensed under the MIT License - see the `LICENSE` file for details.
