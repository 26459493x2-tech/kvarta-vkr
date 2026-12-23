"""Service startup: python -m server.serve. Configuration is read from environment."""
import logging, os
from pathlib import Path
from waitress import serve
from . import app
from .wsgi import application

def main():
    app.DB=Path(os.environ.get('KLYUCH_DB',str(app.DB)))
    app.init_db(os.environ.get('KLYUCH_SEED_DEMO','0')=='1')
    logging.basicConfig(level=logging.INFO,format='%(levelname)s %(name)s: %(message)s')
    serve(application,host=os.environ.get('KLYUCH_HOST','127.0.0.1'),port=int(os.environ.get('KLYUCH_PORT','8765')),
          threads=4,connection_limit=50,channel_timeout=30,max_request_body_size=app.MAX_BODY,
          expose_tracebacks=False,clear_untrusted_proxy_headers=True,
          trusted_proxy='127.0.0.1',trusted_proxy_headers={'x-forwarded-for','x-forwarded-proto'},ident='Kvarta')

if __name__=='__main__':main()
