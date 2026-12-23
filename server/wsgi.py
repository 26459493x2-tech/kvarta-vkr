"""WSGI entry point used by Waitress behind the HTTPS reverse proxy."""
import json, logging, sqlite3, threading, time
from collections import defaultdict, deque
from http import HTTPStatus
from urllib.parse import parse_qs
from . import app

LOG=logging.getLogger('klyuch')
_auth_attempts=defaultdict(deque)
_attempt_lock=threading.Lock()

def auth_limit(ip,now=None):
    now=time.monotonic() if now is None else now
    with _attempt_lock:
        # Bound stale entries as well as attempts per client.
        if len(_auth_attempts)>5000:
            for key in list(_auth_attempts):
                if not _auth_attempts[key] or _auth_attempts[key][-1]<now-60:del _auth_attempts[key]
        attempts=_auth_attempts[ip]
        while attempts and attempts[0]<now-60:attempts.popleft()
        if len(attempts)>=20:raise app.ApiError(429,'Слишком много попыток входа. Повторите через минуту.')
        attempts.append(now)

def application(environ,start_response):
    status=200
    try:
        method=environ.get('REQUEST_METHOD','GET')
        path=environ.get('PATH_INFO','/').rstrip('/') or '/'
        if method not in ('GET','POST','PATCH'):raise app.ApiError(405,'Метод не поддерживается')
        if method=='POST' and path in ('/auth/login','/auth/register'):auth_limit(environ.get('REMOTE_ADDR','unknown'))
        length=app.integer(environ.get('CONTENT_LENGTH') or '0','Размер запроса',0,app.MAX_BODY)
        if length and environ.get('CONTENT_TYPE','').split(';')[0].strip().lower()!='application/json':raise app.ApiError(415,'Требуется application/json')
        try:
            raw=environ['wsgi.input'].read(length) if length else b''
            if len(raw)!=length:raise app.ApiError(400,'Неполное тело запроса')
            data=json.loads(raw) if raw else {}
        except (ValueError,UnicodeDecodeError):raise app.ApiError(400,'Некорректный JSON')
        if not isinstance(data,dict):raise app.ApiError(400,'Ожидается JSON-объект')
        service=app.ApiService({'Authorization':environ.get('HTTP_AUTHORIZATION','')})
        with app.db() as conn:payload=service.route(conn,method,path,parse_qs(environ.get('QUERY_STRING','')),data)
    except app.ApiError as error:status=error.status;payload={'error':error.message}
    except sqlite3.IntegrityError:status=409;payload={'error':'Такая запись уже существует. Обновите данные.'}
    except Exception:
        LOG.exception('Unhandled API exception');status=500;payload={'error':'Не удалось выполнить запрос. Повторите позже.'}
    body=json.dumps(payload,ensure_ascii=False,allow_nan=False).encode('utf8')
    headers=[('Content-Type','application/json; charset=utf-8'),('Content-Length',str(len(body))),('Cache-Control','no-store'),('X-Content-Type-Options','nosniff')]
    if status==429:headers.append(('Retry-After','60'))
    start_response(str(status)+' '+HTTPStatus(status).phrase,headers)
    return [body]
