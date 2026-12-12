# PDF Master

PDF Master is a Kotlin and Spring Boot REST API for common PDF operations. It can merge files, apply text watermarks, extract PDF text into a Word document, and render PDF pages as PNG images.

## Features

- Combine multiple PDFs in the supplied order.
- Add configurable text, font size, and rotation watermarks.
- Convert PDF text to a DOCX document.
- Render PDF pages as PNG images and return them as a compressed archive.
- Explore the API through an OpenAPI specification and Swagger UI.
- Package and deploy the service with Docker or Kubernetes.

## Technology stack

| Area | Technology |
| --- | --- |
| Language | Kotlin 2.3.10 on Java 25 |
| Framework | Spring Boot 4.0.3, Spring Web MVC, and Spring Security |
| Build | Gradle 9.3.1 wrapper |
| PDF processing | Apache PDFBox 3.0.6 |
| Word documents | Apache POI 5.5.1 |
| API documentation | Springdoc OpenAPI 3.1.0 |
| Quality and tests | ktlint and JUnit 5 |
| Operations | Spring Boot Actuator, Docker, and Kubernetes |

## Requirements

- Java Development Kit 25 for local development.
- Docker for container builds.
- `kubectl` and a Kubernetes cluster for deployment.

The Gradle wrapper is included, so a system-wide Gradle installation is not required.

## Run locally

Set the Firebase Auth and Google OAuth configuration, then start the application from the repository root:

```bash
cd backend
export FIREBASE_PROJECT_ID=your-firebase-project-id
export FIREBASE_WEB_API_KEY=your-firebase-web-api-key
export GOOGLE_CLIENT_ID=your-google-oauth-web-client-id
export GOOGLE_CLIENT_SECRET=your-google-oauth-web-client-secret
export FIREBASE_AUTH_REDIRECT_URI=http://localhost:8080/auth/callback
./gradlew bootRun
```

On Windows PowerShell:

```powershell
cd backend
$env:FIREBASE_PROJECT_ID = "your-firebase-project-id"
$env:FIREBASE_WEB_API_KEY = "your-firebase-web-api-key"
$env:GOOGLE_CLIENT_ID = "your-google-oauth-web-client-id"
$env:GOOGLE_CLIENT_SECRET = "your-google-oauth-web-client-secret"
$env:FIREBASE_AUTH_REDIRECT_URI = "http://localhost:8080/auth/callback"
.\gradlew.bat bootRun
```

The service starts on `http://localhost:8080` by default.

Enable **Google** as a sign-in provider in Firebase Authentication (which displays the **Web client ID** and **Web client secret** under *Web SDK configuration*), and add `http://localhost:8080/auth/callback` to the OAuth client's **Authorized redirect URIs** in Google Cloud Console. Production must use its public HTTPS callback, for example `https://pdftoolbox.link/auth/callback`.

## Build, test, and format

Run these commands from `backend/`:

```bash
./gradlew build
./gradlew test
./gradlew ktlintCheck
./gradlew ktlintFormat
```

The application JAR is written to `backend/build/libs/`.

## API

Spring completes Google OAuth 2.0 PKCE login and exchanges the Google ID token with Firebase Authentication (`accounts:signInWithIdp`) for a Firebase ID token and refresh token, storing both in `Secure`, `HttpOnly`, `SameSite=Lax` cookies; tokens are never exposed to browser JavaScript or local storage. Spring refreshes the session via Firebase Secure Token API, validates each RS256 Firebase ID token's signature, issuer, expiry, and project audience, and requires a CSRF token for state-changing requests. All PDF endpoints use `multipart/form-data` under `/api/pdf`.

| Method | Endpoint | Parameters | Result |
| --- | --- | --- | --- |
| `GET` | `/api/user/me` | None (uses session cookie) | Authenticated user info JSON (`uid`, `email`, `emailVerified`, `name`, `picture`, `signInProvider`) |
| `POST` | `/api/pdf/combine` | `files`: multiple PDFs | `combined.pdf` |
| `POST` | `/api/pdf/add-watermark` | `file`, `watermarkText`, `fontSize`, `rotation` | `watermarked.pdf` |
| `POST` | `/api/pdf/convert` | `file`, `fileType`: `DOCX` or `PNG` | `word.docx` or `images.zip` |

DOCX conversion extracts text only and does not preserve the source layout. PNG conversion renders each page at 300 DPI and returns a zip of PNG files. Uploads are rejected if they are not PDFs, are empty, exceed 20MB, or exceed 100 pages.

Once the application is running:

- OpenAPI specification: `http://localhost:8080/openapi`
- Authenticated Swagger UI: `http://localhost:8080/docs/index.html`
- Actuator endpoints: `http://localhost:8080/actuator`

## Docker

Pull and run the prebuilt image from Docker Hub:

```bash
docker pull weichunlai/pdf-master:latest
docker run --rm -p 8080:8080 \
  -e FIREBASE_PROJECT_ID=your-firebase-project-id \
  -e FIREBASE_WEB_API_KEY=your-firebase-web-api-key \
  -e GOOGLE_CLIENT_ID=your-google-oauth-web-client-id \
  -e GOOGLE_CLIENT_SECRET=your-google-oauth-web-client-secret \
  -e FIREBASE_AUTH_REDIRECT_URI=http://localhost:8080/auth/callback \
  weichunlai/pdf-master:latest
```

The API is then available at `http://localhost:8080`, with authenticated Swagger UI at `http://localhost:8080/docs/index.html`. Press `Ctrl+C` to stop and remove the container.

To build the image from source instead, run these commands from `backend/`:

```bash
docker build -t pdf-master .
docker run --rm -p 8080:8080 pdf-master
```

The multi-stage image builds the application with Java 25 and runs it as an unprivileged user on a jlink custom Java 25 runtime.

## Kubernetes

The repository includes a Deployment, ClusterIP Service, and Ingress definition. Apply them from `backend/`:

```bash
kubectl apply -f deployment.yaml
kubectl apply -f service.yaml
kubectl apply -f ingress.yaml
```

The Deployment currently uses the `weichunlai/pdf-master:latest` image, and the Ingress expects the host name `minikube`. Update those values for your registry and environment before deployment.

## Project structure

```text
.
├── backend/
│   ├── src/main/kotlin/       # Spring Boot application and PDF API
│   ├── src/main/resources/    # Application configuration
│   ├── src/test/kotlin/       # Application tests
│   ├── Dockerfile             # Multi-stage container build
│   └── *.yaml                 # Kubernetes manifests
└── myke.yml                   # Repository task discovery
```
