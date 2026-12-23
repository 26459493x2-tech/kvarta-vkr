"""Кварта: a small HTTP/SQLite service for the Android graduation project.

Run: python server/app.py --demo --port 8765
Only the standard Python library is needed. Default bind is loopback.
"""
from __future__ import annotations
import argparse, base64, hashlib, hmac, json, os, re, secrets, sqlite3, time
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

DB = Path(__file__).parent / "data" / "klyuch.sqlite3"
PASSWORD_ROUNDS = 240_000
MAX_BODY = 2_000_000

class ApiError(Exception):
    def __init__(self, status, message): self.status=status; self.message=message

def password_hash(password, salt=None):
    salt=salt or secrets.token_hex(16)
    return salt + "$" + hashlib.pbkdf2_hmac("sha256", password.encode(), bytes.fromhex(salt), PASSWORD_ROUNDS).hex()

def password_ok(password, encoded):
    return hmac.compare_digest(password_hash(password,encoded.split("$")[0]),encoded)

@contextmanager
def db():
    conn=sqlite3.connect(DB,timeout=10);conn.row_factory=sqlite3.Row
    conn.execute("PRAGMA foreign_keys=ON")
    conn.create_function("CASEFOLD",1,lambda value:str(value or "").casefold(),deterministic=True)
    try:
        yield conn;conn.commit()
    except Exception:
        conn.rollback();raise
    finally:conn.close()

def init_db(demo=False):
    DB.parent.mkdir(parents=True,exist_ok=True)
    with db() as c:
        c.executescript('''
        PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS users(id INTEGER PRIMARY KEY,name TEXT NOT NULL,email TEXT NOT NULL UNIQUE,password TEXT NOT NULL,role TEXT NOT NULL CHECK(role IN ('tenant','landlord')));
        CREATE TABLE IF NOT EXISTS sessions(token_hash TEXT PRIMARY KEY,user_id INTEGER NOT NULL REFERENCES users(id),expires INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS listings(id INTEGER PRIMARY KEY,owner_id INTEGER NOT NULL REFERENCES users(id),title TEXT NOT NULL,city TEXT NOT NULL,address TEXT NOT NULL,price INTEGER NOT NULL CHECK(price>0),rooms INTEGER NOT NULL CHECK(rooms BETWEEN 0 AND 10),area REAL NOT NULL CHECK(area>0),description TEXT NOT NULL,photo TEXT NOT NULL DEFAULT '',image_key INTEGER NOT NULL DEFAULT 0,published INTEGER NOT NULL DEFAULT 1,created_at INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS favorites(user_id INTEGER NOT NULL REFERENCES users(id),listing_id INTEGER NOT NULL REFERENCES listings(id),PRIMARY KEY(user_id,listing_id));
        CREATE TABLE IF NOT EXISTS requests(id INTEGER PRIMARY KEY,listing_id INTEGER NOT NULL REFERENCES listings(id),tenant_id INTEGER NOT NULL REFERENCES users(id),status TEXT NOT NULL CHECK(status IN ('pending','accepted','rejected','cancelled','completed')),note TEXT NOT NULL,created_at INTEGER NOT NULL);
        CREATE UNIQUE INDEX IF NOT EXISTS active_request ON requests(listing_id,tenant_id) WHERE status IN ('pending','accepted');
        CREATE INDEX IF NOT EXISTS request_tenant ON requests(tenant_id,created_at);
        CREATE TABLE IF NOT EXISTS messages(id INTEGER PRIMARY KEY,request_id INTEGER NOT NULL REFERENCES requests(id),sender_id INTEGER NOT NULL REFERENCES users(id),body TEXT NOT NULL,client_id TEXT NOT NULL,created_at INTEGER NOT NULL,UNIQUE(sender_id,client_id));
        CREATE INDEX IF NOT EXISTS message_request ON messages(request_id,id);
        ''')
        # Additive migration preserves accounts, favorites and existing requests.
        existing={row['name'] for row in c.execute('PRAGMA table_info(listings)')}
        additions={'source_url':"TEXT NOT NULL DEFAULT ''",'source_name':"TEXT NOT NULL DEFAULT ''",
            'observed_at':'INTEGER NOT NULL DEFAULT 0','source_updated_at':"TEXT NOT NULL DEFAULT ''",
            'floor_label':"TEXT NOT NULL DEFAULT ''",'price_note':"TEXT NOT NULL DEFAULT ''",
            'property_type':"TEXT NOT NULL DEFAULT 'apartment' CHECK(property_type IN ('apartment','room','house'))",
            'rent_period':"TEXT NOT NULL DEFAULT 'month' CHECK(rent_period IN ('month','day'))"}
        for column,definition in additions.items():
            if column not in existing:c.execute('ALTER TABLE listings ADD COLUMN '+column+' '+definition)
        c.execute("CREATE UNIQUE INDEX IF NOT EXISTS external_listing_url ON listings(source_url) WHERE source_url<>''")
        c.execute('CREATE INDEX IF NOT EXISTS listing_kind_period ON listings(published,property_type,rent_period)')
        if demo and not c.execute("SELECT 1 FROM users LIMIT 1").fetchone():
            c.execute("INSERT INTO users(name,email,password,role) VALUES(?,?,?,?)",("Анна · демо-арендодатель","owner@demo.local",password_hash("Demo2026!"),"landlord"))
            c.execute("INSERT INTO users(name,email,password,role) VALUES(?,?,?,?)",("Андрей · демо-арендатор","tenant@demo.local",password_hash("Demo2026!"),"tenant"))
            examples=[("Светлая квартира у парка","Нижний Новгород","Советский район · демонстрационный адрес",42000,2,58,0),
                ("Студия с большим окном","Нижний Новгород","Нижегородский район · демонстрационный адрес",29000,0,29,1),
                ("Пространство для всей семьи","Нижний Новгород","Московский район · демонстрационный адрес",55000,3,82,2),
                ("Уютная квартира в центре","Казань","Вахитовский район · демонстрационный адрес",38000,1,41,3),
                ("Тихое место рядом с набережной","Нижний Новгород","Канавинский район · демонстрационный адрес",36000,1,43,4),
                ("Современная двухкомнатная","Москва","Даниловский район · демонстрационный адрес",95000,2,63,5)]
            for title,city,address,price,rooms,area,image in examples:
                c.execute("INSERT INTO listings(owner_id,title,city,address,price,rooms,area,description,image_key,created_at) VALUES(1,?,?,?,?,?,?,?,?,?)",(title,city,address,price,rooms,area,"Демонстрационное объявление для проверки приложения. Долгосрочная аренда жилья: отдельная кухня, место для работы и удобный транспорт. Условия и время просмотра можно обсудить в заявке. Все объекты вымышлены.",image,int(time.time())))

def required_text(data,key,label,min_len=1,max_len=300):
    value=data.get(key,"")
    if not isinstance(value,str):raise ApiError(400,"Некорректное поле: "+label)
    value=value.strip()
    if not min_len<=len(value)<=max_len:raise ApiError(400,f"{label}: от {min_len} до {max_len} символов")
    return value

def integer(value,label,minimum,maximum):
    if isinstance(value,bool):raise ApiError(400,"Некорректное поле: "+label)
    try:
        number=int(value)
        if str(number)!=str(value).strip():raise ValueError()
    except (ValueError,TypeError):raise ApiError(400,"Введите целое число: "+label)
    if not minimum<=number<=maximum:raise ApiError(400,"Недопустимое значение: "+label)
    return number

def listing_fields(data):
    title=required_text(data,"title","Заголовок",5,100)
    city=required_text(data,"city","Город",2,80)
    address=required_text(data,"address","Адрес",5,200)
    description=required_text(data,"description","Описание",10,4000)
    price=integer(data.get("price"),"Цена",1,100_000_000)
    rooms=integer(data.get("rooms"),"Комнаты",0,10)
    try:area=float(data.get("area"))
    except (ValueError,TypeError):raise ApiError(400,"Введите площадь числом")
    if not 1<=area<=10000:raise ApiError(400,"Площадь должна быть от 1 до 10000 м²")
    photo=data.get("photo","")
    if not isinstance(photo,str) or len(photo)>1_500_000:raise ApiError(400,"Фотография слишком большая")
    if photo:
        try:
            raw=base64.b64decode(photo,validate=True)
            if not (raw.startswith(b'\xff\xd8\xff') or raw.startswith(b'\x89PNG\r\n\x1a\n')):raise ValueError()
        except Exception:raise ApiError(400,"Нужна фотография JPEG или PNG")
    kind=data.get('property_type','apartment');period=data.get('rent_period','month')
    if kind not in ('apartment','room','house'):raise ApiError(400,'Выберите вид жилья')
    if period not in ('month','day'):raise ApiError(400,'Выберите срок аренды')
    return title,city,address,price,rooms,area,description,photo,kind,period

def public_user(row):return {k:row[k] for k in ("id","name","email","role")}

def listing_json(c,row,user_id=0):
    result=dict(row)
    result["favorite"]=bool(c.execute("SELECT 1 FROM favorites WHERE user_id=? AND listing_id=?",(user_id,row["id"])).fetchone())
    result["published"]=bool(result["published"])
    result['external']=bool(result['source_url'])
    result['can_apply']=bool(result['published'] and not result['external'])
    if result['external']:result['owner_name']='Внешний каталог: '+result['source_name']
    return result

LISTING_SELECT="SELECT l.*,u.name AS owner_name FROM listings l JOIN users u ON u.id=l.owner_id"
REQUEST_SELECT="""SELECT r.*,l.title,l.city,l.address,l.price,l.image_key,l.photo,l.owner_id,
    l.property_type,l.rent_period,t.name AS tenant_name,o.name AS owner_name FROM requests r JOIN listings l ON l.id=r.listing_id
    JOIN users t ON t.id=r.tenant_id JOIN users o ON o.id=l.owner_id"""

def request_for(c,request_id,user_id):
    row=c.execute(REQUEST_SELECT+" WHERE r.id=?",(request_id,)).fetchone()
    if not row or user_id not in (row["owner_id"],row["tenant_id"]):raise ApiError(404,"Заявка не найдена")
    return row

class Handler(BaseHTTPRequestHandler):
    server_version="Kvarta/0.1"
    def log_message(self,fmt,*args):
        # Do not log bodies, authorization headers, or credentials.
        print(time.strftime("%H:%M:%S"),self.command,urlparse(self.path).path,args[1] if len(args)>1 else "",flush=True)
    def send_json(self,status,payload):
        raw=json.dumps(payload,ensure_ascii=False,allow_nan=False).encode()
        self.send_response(status);self.send_header("Content-Type","application/json; charset=utf-8")
        self.send_header("Content-Length",str(len(raw)));self.send_header("Cache-Control","no-store")
        self.send_header("X-Content-Type-Options","nosniff");self.end_headers();self.wfile.write(raw)
    def do_GET(self):self.handle_api()
    def do_POST(self):self.handle_api()
    def do_PATCH(self):self.handle_api()
    def handle_api(self):
        try:
            length=integer(self.headers.get("Content-Length","0"),"Размер запроса",0,MAX_BODY)
            try:data=json.loads(self.rfile.read(length)) if length else {}
            except (ValueError,UnicodeDecodeError):raise ApiError(400,"Некорректный JSON")
            if not isinstance(data,dict):raise ApiError(400,"Ожидается JSON-объект")
            u=urlparse(self.path);q=parse_qs(u.query);path=u.path.rstrip("/") or "/"
            with db() as c:payload=ApiService(self.headers).route(c,self.command,path,q,data)
            self.send_json(200,payload)
        except ApiError as e:self.send_json(e.status,{"error":e.message})
        except sqlite3.IntegrityError:self.send_json(409,{"error":"Такая запись уже существует. Обновите данные."})
        except Exception as e:
            print("Server error:",type(e).__name__,flush=True);self.send_json(500,{"error":"Не удалось выполнить запрос. Повторите позже."})

class ApiService:
    """Transport-independent routes shared by the development and WSGI servers."""
    def __init__(self,headers=None):self.headers=headers or {}
    def user(self,c,optional=False):
        auth=self.headers.get("Authorization","")
        if auth.startswith("Bearer "):
            digest=hashlib.sha256(auth[7:].encode()).hexdigest()
            row=c.execute("SELECT u.* FROM users u JOIN sessions s ON s.user_id=u.id WHERE s.token_hash=? AND s.expires>?",(digest,int(time.time()))).fetchone()
            if row:return row
        if optional:return None
        raise ApiError(401,"Войдите в учетную запись")
    def route(self,c,method,path,q,data):
        if method=="GET" and path=="/health":return {"ok":True,"service":"Кварта","version":"0.1.2"}
        if method=='GET' and path=='/catalog-info':
            groups=[dict(row) for row in c.execute("SELECT source_name,property_type,rent_period,COUNT(*) AS count,MAX(observed_at) AS observed_at FROM listings WHERE published=1 AND source_url<>'' GROUP BY source_name,property_type,rent_period")]
            return {'external_listings':sum(row['count'] for row in groups),'groups':groups,'one_time_snapshot':True}
        if method=="POST" and path in ("/auth/login","/auth/register"):
            email=required_text(data,"email","Почта",3,150).lower()
            password=required_text(data,"password","Пароль",8,128)
            if not re.fullmatch(r"[^\s@]+@[^\s@]+\.[^\s@]+",email):raise ApiError(400,"Проверьте адрес почты")
            if path.endswith("register"):
                if email.endswith('@catalog.klyuch.invalid'):raise ApiError(400,'Этот адрес зарезервирован для внешнего каталога')
                name=required_text(data,"name","Имя",2,80);role=data.get("role")
                if role not in ("tenant","landlord"):raise ApiError(400,"Выберите роль")
                if c.execute("SELECT 1 FROM users WHERE email=?",(email,)).fetchone():raise ApiError(409,"Эта почта уже зарегистрирована")
                c.execute("INSERT INTO users(name,email,password,role) VALUES(?,?,?,?)",(name,email,password_hash(password),role))
            user=c.execute("SELECT * FROM users WHERE email=?",(email,)).fetchone()
            if not user or not password_ok(password,user["password"]):raise ApiError(401,"Неверная почта или пароль")
            token=secrets.token_urlsafe(32)
            c.execute("DELETE FROM sessions WHERE expires<?",(int(time.time()),))
            c.execute("INSERT INTO sessions VALUES(?,?,?)",(hashlib.sha256(token.encode()).hexdigest(),user["id"],int(time.time())+7*86400))
            return {"token":token,"user":public_user(user)}
        if method=="GET" and path=="/me":return {"user":public_user(self.user(c))}
        if method=="POST" and path=="/auth/logout":
            self.user(c);token=self.headers.get("Authorization","")[7:]
            c.execute("DELETE FROM sessions WHERE token_hash=?",(hashlib.sha256(token.encode()).hexdigest(),));return {"ok":True}
        if method=="GET" and path=="/listings":
            user=self.user(c,True);uid=user["id"] if user else 0;where=[];params=[]
            if q.get("mine")==["1"]:
                if not user:raise ApiError(401,"Войдите в учетную запись")
                where.append("l.owner_id=?");params.append(uid)
            else:where.append("l.published=1")
            # Legacy clients label prices per month; require explicit 'all' for mixed periods.
            period=q.get('rent_period',['month'])[0]
            if period not in ('month','day','all'):raise ApiError(400,'Некорректный срок аренды')
            if period!='all':where.append('l.rent_period=?');params.append(period)
            kind=q.get('property_type',['all' if 'rent_period' in q else 'apartment'])[0]
            if kind not in ('apartment','room','house','all'):raise ApiError(400,'Некорректный вид жилья')
            if kind!='all':where.append('l.property_type=?');params.append(kind)
            if q.get("favorite")==["1"]:
                if not user:raise ApiError(401,"Войдите в учетную запись")
                where.append("EXISTS(SELECT 1 FROM favorites f WHERE f.listing_id=l.id AND f.user_id=?)");params.append(uid)
            for key,column in (("city","l.city"),("q","l.title || ' ' || l.address || ' ' || l.city")):
                if q.get(key):where.append("CASEFOLD("+column+") LIKE ?");params.append('%'+q[key][0][:100].casefold()+'%')
            for key,op in (("min_price",">="),("max_price","<=")):
                if q.get(key):where.append("l.price"+op+"?");params.append(integer(q[key][0],"Цена",0,100_000_000))
            if q.get("rooms"):
                rooms=integer(q['rooms'][0],'Комнаты',0,10)
                where.append('l.rooms=?');params.append(rooms)
                if rooms==0:where.append("l.property_type='apartment'")
            offset=integer(q.get("offset",["0"])[0],"Страница",0,2_000_000)
            condition=" WHERE "+" AND ".join(where)
            total=c.execute("SELECT COUNT(*) FROM listings l"+condition,params).fetchone()[0]
            rows=c.execute(LISTING_SELECT+condition+" ORDER BY l.id DESC LIMIT 12 OFFSET ?",[*params,offset]).fetchall()
            snapshot=c.execute("SELECT MAX(observed_at) FROM listings WHERE published=1 AND source_url<>''").fetchone()[0]
            return {"items":[listing_json(c,r,uid) for r in rows],"total":total,"offset":offset,"has_more":offset+len(rows)<total,'external_snapshot_at':snapshot or 0}
        match=re.fullmatch(r"/listings/(\d+)",path)
        if match and method=="GET":
            user=self.user(c,True);uid=user["id"] if user else 0
            row=c.execute(LISTING_SELECT+" WHERE l.id=?",(int(match[1]),)).fetchone()
            if not row or (not row["published"] and uid!=row["owner_id"] and not c.execute("SELECT 1 FROM requests WHERE listing_id=? AND tenant_id=?",(row["id"],uid)).fetchone()):raise ApiError(404,"Объявление недоступно")
            return {"listing":listing_json(c,row,uid)}
        if (path=="/listings" and method=="POST") or (match and method=="PATCH"):
            user=self.user(c)
            if user["role"]!="landlord":raise ApiError(403,"Публикация доступна арендодателю")
            if match:
                row=c.execute("SELECT * FROM listings WHERE id=? AND owner_id=?",(int(match[1]),user["id"])).fetchone()
                if not row:raise ApiError(404,"Ваше объявление не найдено")
                if row['source_url']:raise ApiError(403,'Импортированное объявление изменяется на сайте источника')
                merged=dict(row);merged.update(data);fields=listing_fields(merged)
                published=merged.get("published",True)
                if not isinstance(published,(bool,int)) or published not in (0,1):raise ApiError(400,"Некорректный статус публикации")
                c.execute("UPDATE listings SET title=?,city=?,address=?,price=?,rooms=?,area=?,description=?,photo=?,property_type=?,rent_period=?,published=? WHERE id=?",(*fields,int(published),row["id"]));ident=row["id"]
            else:
                fields=listing_fields(data)
                cur=c.execute("INSERT INTO listings(owner_id,title,city,address,price,rooms,area,description,photo,property_type,rent_period,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",(user["id"],*fields,int(time.time())));ident=cur.lastrowid
            return {"listing":listing_json(c,c.execute(LISTING_SELECT+" WHERE l.id=?",(ident,)).fetchone(),user["id"])}
        match=re.fullmatch(r"/favorites/(\d+)",path)
        if match and method=="POST":
            user=self.user(c);ident=int(match[1])
            if not c.execute("SELECT 1 FROM listings WHERE id=? AND published=1",(ident,)).fetchone():raise ApiError(404,"Объявление недоступно")
            exists=c.execute("SELECT 1 FROM favorites WHERE user_id=? AND listing_id=?",(user["id"],ident)).fetchone()
            if exists:c.execute("DELETE FROM favorites WHERE user_id=? AND listing_id=?",(user["id"],ident))
            else:c.execute("INSERT INTO favorites VALUES(?,?)",(user["id"],ident))
            return {"favorite":not bool(exists)}
        if path=="/requests" and method=="GET":
            user=self.user(c)
            items=[]
            for row in c.execute(REQUEST_SELECT+" WHERE r.tenant_id=? OR l.owner_id=? ORDER BY r.id DESC",(user["id"],user["id"])).fetchall():
                item=dict(row);item.pop("photo",None);items.append(item)
            return {"items":items}
        if path=="/requests" and method=="POST":
            user=self.user(c)
            if user["role"]!="tenant":raise ApiError(403,"Заявку может отправить арендатор")
            lid=integer(data.get("listing_id"),"Объект",1,2**31-1);note=required_text(data,"note","Сообщение",5,2000)
            listing=c.execute("SELECT * FROM listings WHERE id=? AND published=1",(lid,)).fetchone()
            if not listing:raise ApiError(404,"Объявление уже недоступно")
            if listing['source_url']:raise ApiError(409,'Это внешнее объявление. Связаться с автором можно по ссылке на сайт источника.')
            if listing["owner_id"]==user["id"]:raise ApiError(400,"Нельзя отправить заявку себе")
            if c.execute("SELECT 1 FROM requests WHERE listing_id=? AND tenant_id=? AND status IN ('pending','accepted')",(lid,user["id"])).fetchone():raise ApiError(409,"У вас уже есть активная заявка по этому объекту")
            cur=c.execute("INSERT INTO requests(listing_id,tenant_id,status,note,created_at) VALUES(?,?,'pending',?,?)",(lid,user["id"],note,int(time.time())))
            ident=cur.lastrowid
            c.execute("INSERT INTO messages(request_id,sender_id,body,client_id,created_at) VALUES(?,?,?,?,?)",(ident,user["id"],note,'initial-'+secrets.token_hex(12),int(time.time())))
            return {"request":dict(request_for(c,ident,user["id"]))}
        match=re.fullmatch(r"/requests/(\d+)",path)
        if match and method=="PATCH":
            user=self.user(c);row=request_for(c,int(match[1]),user["id"]);new=data.get("status")
            owner=user["id"]==row["owner_id"]
            allowed={"pending":{"accepted","rejected"},"accepted":{"completed"}} if owner else {"pending":{"cancelled"},"accepted":{"cancelled"}}
            if new not in allowed.get(row["status"],set()):raise ApiError(409,"Этот переход статуса недоступен")
            updated=c.execute("UPDATE requests SET status=? WHERE id=? AND status=?",(new,row["id"],row["status"]))
            if updated.rowcount!=1:raise ApiError(409,"Статус уже изменился. Обновите заявку.")
            return {"request":dict(request_for(c,row["id"],user["id"]))}
        match=re.fullmatch(r"/requests/(\d+)/messages",path)
        if match and method in ("GET","POST"):
            user=self.user(c);row=request_for(c,int(match[1]),user["id"])
            if method=="POST":
                if row["status"] not in ("pending","accepted"):raise ApiError(409,"Переписка по закрытой заявке доступна только для чтения")
                body=required_text(data,"body","Сообщение",1,2000);client=required_text(data,"client_id","Идентификатор сообщения",8,100)
                old=c.execute("SELECT * FROM messages WHERE sender_id=? AND client_id=?",(user["id"],client)).fetchone()
                if old and (old["request_id"]!=row["id"] or old["body"]!=body):raise ApiError(409,"Идентификатор уже использован для другого сообщения")
                c.execute("INSERT OR IGNORE INTO messages(request_id,sender_id,body,client_id,created_at) VALUES(?,?,?,?,?)",(row["id"],user["id"],body,client,int(time.time())))
            items=[dict(m) for m in c.execute("SELECT m.*,u.name AS sender_name FROM messages m JOIN users u ON u.id=m.sender_id WHERE request_id=? ORDER BY m.id",(row["id"],))]
            return {"items":items,"request":dict(row)}
        raise ApiError(404,"Метод не найден")

if __name__=="__main__":
    parser=argparse.ArgumentParser();parser.add_argument("--host",default="127.0.0.1");parser.add_argument("--port",type=int,default=8765);parser.add_argument("--db",type=Path);parser.add_argument("--demo",action="store_true");args=parser.parse_args()
    if args.db:DB=args.db
    init_db(args.demo)
    print(f"Кварта: http://{args.host}:{args.port} | demo={args.demo}",flush=True)
    try:ThreadingHTTPServer((args.host,args.port),Handler).serve_forever()
    except KeyboardInterrupt:print("Server stopped",flush=True)
