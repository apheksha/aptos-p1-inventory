# Image for the mock payment provider (stdlib only, no pip install).
FROM python:3.12-slim
WORKDIR /harness
COPY payment_mock.py .
EXPOSE 9000
CMD ["python3", "-u", "payment_mock.py"]
