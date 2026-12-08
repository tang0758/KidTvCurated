FROM python:3.12-slim

WORKDIR /app
COPY db.py server.py ./
COPY static ./static

ENV TZ=Asia/Shanghai \
    PYTHONUNBUFFERED=1 \
    FAMILY_BOARD_HOST=0.0.0.0 \
    FAMILY_BOARD_PORT=8780 \
    FAMILY_BOARD_DB=/app/data/family.db

EXPOSE 8780
VOLUME ["/app/data"]

CMD ["python", "server.py"]
