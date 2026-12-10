FROM python:3.12-slim

RUN apt-get update && apt-get install -y --no-install-recommends \
    libgl1 \
    libglib2.0-0 \
    libgomp1 \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY server/ ./server/
COPY MCTV.apk ./MCTV.apk
COPY mobile-apk/app/build.gradle.kts ./mobile-apk/app/build.gradle.kts

ENV PORT=7860
EXPOSE 7860

CMD ["python", "server/app.py", "--host", "0.0.0.0", "--port", "7860"]
