# API Reference (CURL Samples)

Use these commands to interact with your deployed Digital Memory Engine.

## Base URL
- **Production**: `https://digital-memory-engine.onrender.com/api/v1`
- **Local**: `http://localhost:8082/api/v1`

## Authentication

Create an account before calling the protected APIs. The password must be at least 8 characters and include a number and a special character.

```bash
curl -X POST "https://digital-memory-engine.onrender.com/api/v1/auth/signup" \
  -H "Content-Type: application/json" \
  -d '{
    "username": "your-username",
    "password": "your-password1!"
  }'
```

Use HTTP Basic authentication on protected endpoints:

```bash
curl --user "your-username:your-password1!" \
  "https://digital-memory-engine.onrender.com/api/v1/auth/me"
```

---

## 1. Memories

### Create a Memory
```bash
curl -X POST "https://digital-memory-engine.onrender.com/api/v1/memories" \
  -H "Content-Type: application/json" \
  --user "your-username:your-password1!" \
  -d '{
    "title": "Kafka partitions",
    "content": "Learned about Kafka partitions today. They allow parallel processing within a topic.",
    "importanceScore": 5
  }'
```

### Get All Memories (Paginated)
```bash
curl "https://digital-memory-engine.onrender.com/api/v1/memories?page=0&size=10" \
  --user "your-username:your-password1!"
```

### Get Single Memory
```bash
curl "https://digital-memory-engine.onrender.com/api/v1/memories/1" \
  --user "your-username:your-password1!"
```

### Archive (Soft Delete) Memory
```bash
curl -X DELETE "https://digital-memory-engine.onrender.com/api/v1/memories/1" \
  --user "your-username:your-password1!"
```

---

## 2. Intelligence & Search

### Ask a Question (RAG)
```bash
curl -X POST "https://digital-memory-engine.onrender.com/api/v1/ask" \
  -H "Content-Type: application/json" \
  --user "your-username:your-password1!" \
  -d '{
    "question": "What have I learned about distributed systems?"
  }'
```

### Semantic Search
```bash
curl -X POST "https://digital-memory-engine.onrender.com/api/v1/search" \
  -H "Content-Type: application/json" \
  --user "your-username:your-password1!" \
  -d '{
    "query": "kafka config",
    "limit": 5
  }'
```

---

## 3. Graph Relationships

### Get Related Memories
```bash
curl "https://digital-memory-engine.onrender.com/api/v1/relationships/memory/1" \
  --user "your-username:your-password1!"
```

---

## 4. Monitoring (Health)

### Check Health Status
```bash
curl "https://digital-memory-engine.onrender.com/actuator/health"
```
