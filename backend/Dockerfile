FROM python:3.11-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt && useradd --uid 10001 --create-home meassist && mkdir /data && chown meassist /data
COPY app.py lar.py ./
USER meassist
ENV ME_DATABASE=/data/me_assist.db PYTHONUNBUFFERED=1
EXPOSE 8000
CMD ["uvicorn","app:app","--host","0.0.0.0","--port","8000"]
