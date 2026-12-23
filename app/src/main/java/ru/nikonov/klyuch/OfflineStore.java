package ru.nikonov.klyuch;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Autonomous pilot. Accounts, favorites and messages exist only on this device. */
final class OfflineStore extends SQLiteOpenHelper {
    private static OfflineStore instance;
    private final Context context;
    private static final SecureRandom RANDOM=new SecureRandom();
    private static final String LISTING="SELECT l.*,u.name AS owner_name FROM listings l JOIN users u ON u.id=l.owner_id";
    private static final String REQUEST="SELECT r.*,l.title,l.city,l.address,l.price,l.image_key,l.photo,l.owner_id,l.property_type,l.rent_period,t.name AS tenant_name,o.name AS owner_name FROM requests r JOIN listings l ON l.id=r.listing_id JOIN users t ON t.id=r.tenant_id JOIN users o ON o.id=l.owner_id";
    static synchronized OfflineStore get(Context context){if(instance==null)instance=new OfflineStore(context.getApplicationContext());return instance;}
    private OfflineStore(Context context){super(context,"klyuch-offline-v1.sqlite3",null,1);this.context=context;setWriteAheadLoggingEnabled(true);}
    @Override public void onConfigure(SQLiteDatabase db){db.setForeignKeyConstraintsEnabled(true);}
    @Override public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE users(id INTEGER PRIMARY KEY,name TEXT NOT NULL,email TEXT NOT NULL UNIQUE,password TEXT NOT NULL,role TEXT NOT NULL CHECK(role IN ('tenant','landlord')))");
        db.execSQL("CREATE TABLE sessions(token_hash TEXT PRIMARY KEY,user_id INTEGER NOT NULL REFERENCES users(id),expires INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE listings(id INTEGER PRIMARY KEY,owner_id INTEGER NOT NULL REFERENCES users(id),title TEXT NOT NULL,city TEXT NOT NULL,address TEXT NOT NULL,price INTEGER NOT NULL CHECK(price>0),rooms INTEGER NOT NULL CHECK(rooms BETWEEN 0 AND 10),area REAL NOT NULL CHECK(area>0),description TEXT NOT NULL,photo TEXT NOT NULL DEFAULT '',image_key INTEGER NOT NULL DEFAULT 0,published INTEGER NOT NULL DEFAULT 1,created_at INTEGER NOT NULL,property_type TEXT NOT NULL DEFAULT 'apartment',rent_period TEXT NOT NULL DEFAULT 'month',source_url TEXT NOT NULL DEFAULT '',source_name TEXT NOT NULL DEFAULT '',observed_at INTEGER NOT NULL DEFAULT 0,source_updated_at TEXT NOT NULL DEFAULT '',floor_label TEXT NOT NULL DEFAULT '',price_note TEXT NOT NULL DEFAULT '',search_text TEXT NOT NULL,city_key TEXT NOT NULL,is_demo INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE UNIQUE INDEX listing_source ON listings(source_url) WHERE source_url<>''");
        db.execSQL("CREATE INDEX listing_filter ON listings(published,property_type,rent_period)");
        db.execSQL("CREATE TABLE favorites(user_id INTEGER NOT NULL REFERENCES users(id),listing_id INTEGER NOT NULL REFERENCES listings(id),PRIMARY KEY(user_id,listing_id))");
        db.execSQL("CREATE TABLE requests(id INTEGER PRIMARY KEY,listing_id INTEGER NOT NULL REFERENCES listings(id),tenant_id INTEGER NOT NULL REFERENCES users(id),status TEXT NOT NULL CHECK(status IN ('pending','accepted','rejected','cancelled','completed')),note TEXT NOT NULL,created_at INTEGER NOT NULL)");
        db.execSQL("CREATE UNIQUE INDEX active_request ON requests(listing_id,tenant_id) WHERE status IN ('pending','accepted')");
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY,request_id INTEGER NOT NULL REFERENCES requests(id),sender_id INTEGER NOT NULL REFERENCES users(id),body TEXT NOT NULL,client_id TEXT NOT NULL,created_at INTEGER NOT NULL,UNIQUE(sender_id,client_id))");
        db.execSQL("CREATE INDEX message_request ON messages(request_id,id)");
        try{seed(db);}catch(Exception error){throw new IllegalStateException("Не удалось подготовить локальный каталог",error);}
    }
    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion){throw new IllegalStateException("Для новой версии базы требуется явная миграция");}
    private static long now(){return System.currentTimeMillis()/1000;}
    private static String normalized(String value){return value.toLowerCase(Locale.ROOT);}
    private static String random(){byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);return Base64.encodeToString(bytes,Base64.NO_WRAP|Base64.URL_SAFE);}
    private static String digest(String value)throws Exception{byte[] bytes=MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));return Base64.encodeToString(bytes,Base64.NO_WRAP);}
    private static String password(String value,String salt)throws Exception{PBEKeySpec spec=new PBEKeySpec(value.toCharArray(),Base64.decode(salt,Base64.NO_WRAP),240000,256);try{return salt+":"+Base64.encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(),Base64.NO_WRAP);}finally{spec.clearPassword();}}
    private static String password(String value)throws Exception{byte[] salt=new byte[16];RANDOM.nextBytes(salt);return password(value,Base64.encodeToString(salt,Base64.NO_WRAP));}
    private static boolean passwordMatches(String value,String encoded)throws Exception{return encoded.contains(":")&&MessageDigest.isEqual(password(value,encoded.split(":",2)[0]).getBytes(StandardCharsets.UTF_8),encoded.getBytes(StandardCharsets.UTF_8));}
    private static JSONObject row(Cursor cursor)throws Exception{JSONObject out=new JSONObject();for(int i=0;i<cursor.getColumnCount();i++){String name=cursor.getColumnName(i);switch(cursor.getType(i)){case Cursor.FIELD_TYPE_INTEGER:out.put(name,cursor.getLong(i));break;case Cursor.FIELD_TYPE_FLOAT:out.put(name,cursor.getDouble(i));break;case Cursor.FIELD_TYPE_NULL:out.put(name,JSONObject.NULL);break;default:out.put(name,cursor.getString(i));}}return out;}
    private static JSONObject one(SQLiteDatabase db,String sql,String... args)throws Exception{try(Cursor cursor=db.rawQuery(sql,args)){return cursor.moveToFirst()?row(cursor):null;}}
    private static JSONArray many(SQLiteDatabase db,String sql,String... args)throws Exception{JSONArray out=new JSONArray();try(Cursor cursor=db.rawQuery(sql,args)){while(cursor.moveToNext())out.put(row(cursor));}return out;}
    private static long scalar(SQLiteDatabase db,String sql,String... args){try(Cursor cursor=db.rawQuery(sql,args)){return cursor.moveToFirst()?cursor.getLong(0):0;}}
    private static Api.ApiException error(int code,String message){return new Api.ApiException(code,message);}
    private static String text(JSONObject value,String key,String label,int min,int max)throws Exception{Object raw=value.opt(key);if(!(raw instanceof String))throw error(400,"Проверьте поле: "+label);String result=((String)raw).trim();if(result.length()<min||result.length()>max)throw error(400,label+": от "+min+" до "+max+" символов");return result;}
    private static long integer(Object value,String label,long min,long max)throws Exception{try{if(value==null||value==JSONObject.NULL||value instanceof Boolean)throw new IllegalArgumentException();String string=String.valueOf(value);long n=Long.parseLong(string);if(!Long.toString(n).equals(string)||n<min||n>max)throw new IllegalArgumentException();return n;}catch(Exception e){throw error(400,"Недопустимое значение: "+label);}}
    private static String parameter(Uri uri,String key,String fallback){String value=uri.getQueryParameter(key);return value==null?fallback:value;}
    private long addUser(SQLiteDatabase db,String name,String email,String hash,String role){ContentValues v=new ContentValues();v.put("name",name);v.put("email",email);v.put("password",hash);v.put("role",role);return db.insertOrThrow("users",null,v);}
    private static JSONObject publicUser(JSONObject user)throws Exception{return Api.json("id",user.getLong("id"),"name",user.getString("name"),"email",user.getString("email"),"role",user.getString("role"));}
    private JSONObject user(SQLiteDatabase db,String token,boolean optional)throws Exception{JSONObject user=token.isEmpty()?null:one(db,"SELECT u.* FROM users u JOIN sessions s ON s.user_id=u.id WHERE s.token_hash=? AND s.expires>?",digest(token),Long.toString(now()));if(user==null&&!optional)throw error(401,"Войдите в локальную учетную запись");return user;}
    private JSONObject listing(SQLiteDatabase db,JSONObject value,long uid)throws Exception{if(value==null)return null;value.put("published",value.optInt("published")==1);value.put("is_demo",value.optInt("is_demo")==1);boolean external=!value.optString("source_url").isEmpty();value.put("external",external);value.put("can_apply",value.optBoolean("published")&&!external);value.put("favorite",scalar(db,"SELECT COUNT(*) FROM favorites WHERE user_id=? AND listing_id=?",Long.toString(uid),value.optString("id"))>0);if(external)value.put("owner_name","Внешний каталог: "+value.optString("source_name"));value.remove("search_text");value.remove("city_key");return value;}
    private JSONObject requestFor(SQLiteDatabase db,long id,long uid)throws Exception{JSONObject value=one(db,REQUEST+" WHERE r.id=?",Long.toString(id));if(value==null||(uid!=value.getLong("owner_id")&&uid!=value.getLong("tenant_id")))throw error(404,"Заявка не найдена");return value;}
    private ContentValues fields(JSONObject data)throws Exception{
        ContentValues out=new ContentValues();out.put("title",text(data,"title","Заголовок",5,100));out.put("city",text(data,"city","Город",2,80));out.put("address",text(data,"address","Адрес",5,200));out.put("description",text(data,"description","Описание",10,4000));
        out.put("price",integer(data.opt("price"),"Цена",1,100000000));out.put("rooms",integer(data.opt("rooms"),"Комнаты",0,10));
        double area;try{area=Double.parseDouble(data.optString("area"));}catch(Exception e){throw error(400,"Введите площадь числом");}if(!Double.isFinite(area)||area<1||area>10000)throw error(400,"Проверьте площадь");out.put("area",area);
        String kind=data.optString("property_type","apartment"),period=data.optString("rent_period","month");if(!Arrays.asList("apartment","room","house").contains(kind)||!Arrays.asList("month","day").contains(period))throw error(400,"Проверьте вид жилья и период цены");out.put("property_type",kind);out.put("rent_period",period);
        String photo=data.optString("photo","");if(photo.length()>1500000)throw error(400,"Фотография слишком большая");if(!photo.isEmpty()){try{byte[] bytes=Base64.decode(photo,Base64.DEFAULT);boolean jpeg=bytes.length>3&&(bytes[0]&255)==255&&(bytes[1]&255)==216&&(bytes[2]&255)==255;boolean png=bytes.length>8&&(bytes[0]&255)==137&&bytes[1]==80&&bytes[2]==78&&bytes[3]==71;if(!jpeg&&!png)throw new IllegalArgumentException();}catch(Exception e){throw error(400,"Нужна фотография JPEG или PNG");}}out.put("photo",photo);
        out.put("search_text",normalized(out.getAsString("title")+" "+out.getAsString("address")+" "+out.getAsString("city")));out.put("city_key",normalized(out.getAsString("city")));return out;
    }
    private void seed(SQLiteDatabase db)throws Exception{
        long move=addUser(db,"Внешний каталог: Move.ru","move@catalog.klyuch.invalid","!","landlord"),giper=addUser(db,"Внешний каталог: GIPERNN","gipernn@catalog.klyuch.invalid","!","landlord"),daily=addUser(db,"Внешний каталог: Суточно.ру","sutochno@catalog.klyuch.invalid","!","landlord");
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();try(InputStream input=context.getAssets().open("nn-rent-2026-12-02.json")){byte[] bytes=new byte[8192];int count;while((count=input.read(bytes))!=-1)buffer.write(bytes,0,count);}
        JSONObject payload=new JSONObject(buffer.toString("UTF-8"));JSONArray items=payload.getJSONArray("items");long observed=payload.getLong("observed_at");
        for(int i=0;i<items.length();i++){
            JSONObject item=items.getJSONObject(i);String source=item.getString("source_name");item.put("description","Карточка из открытого каталога "+source+". Разовый сбор 02.12.2026. Фотографии, контакты и полные условия доступны в оригинале. Цена и наличие могли измениться.");
            ContentValues v=fields(item);v.put("owner_id",source.equals("Move.ru")?move:source.equals("GIPERNN")?giper:daily);v.put("created_at",observed);v.put("observed_at",observed);
            for(String key:new String[]{"source_url","source_name","source_updated_at","floor_label","price_note"})v.put(key,item.optString(key));
            db.insertOrThrow("listings",null,v);
        }
        long owner=addUser(db,"Демо-арендодатель","owner@demo.local",password("Demo2026!"),"landlord");addUser(db,"Демо-арендатор","tenant@demo.local",password("Demo2026!"),"tenant");
        ContentValues demo=fields(Api.json("title","Демо: квартира для проверки заявки","city","Нижний Новгород","address","Вымышленный адрес для демонстрации","price",35000,"rooms",2,"area",50,"description","Вымышленный объект для проверки локальных заявок и переписки. Это не предложение аренды. Переключитесь между демонстрационными аккаунтами на одном устройстве."));demo.put("owner_id",owner);demo.put("created_at",now());demo.put("is_demo",1);db.insertOrThrow("listings",null,demo);
    }
    synchronized JSONObject request(String method,String path,JSONObject body,String token)throws Exception{
        SQLiteDatabase db=getWritableDatabase();boolean write=!method.equals("GET");if(write)db.beginTransaction();
        try{JSONObject result=route(db,method,Uri.parse("local://device"+path),body==null?new JSONObject():body,token);if(write)db.setTransactionSuccessful();return result;}
        catch(SQLiteConstraintException conflict){throw error(409,"Такая запись уже существует. Обновите данные.");}
        finally{if(write)db.endTransaction();}
    }
    private JSONObject route(SQLiteDatabase db,String method,Uri uri,JSONObject data,String token)throws Exception{
        String path=uri.getPath();if(path==null)path="/";
        if(method.equals("GET")&&path.equals("/health"))return Api.json("ok",true,"service","Кварта","version",BuildConfig.VERSION_NAME,"mode","local");
        if(method.equals("GET")&&path.equals("/catalog-info")){JSONArray groups=many(db,"SELECT source_name,property_type,rent_period,COUNT(*) AS count,MAX(observed_at) AS observed_at FROM listings WHERE published=1 AND source_url<>'' GROUP BY source_name,property_type,rent_period");return Api.json("external_listings",scalar(db,"SELECT COUNT(*) FROM listings WHERE source_url<>'' AND published=1"),"groups",groups,"one_time_snapshot",true,"mode","local");}
        if(method.equals("POST")&&(path.equals("/auth/login")||path.equals("/auth/register"))){String email=normalized(text(data,"email","Почта",3,150)),pass=text(data,"password","Пароль",8,128);if(!email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"))throw error(400,"Проверьте адрес почты");
            if(path.endsWith("register")){if(email.endsWith("@catalog.klyuch.invalid"))throw error(400,"Этот адрес зарезервирован для внешнего каталога");String name=text(data,"name","Имя",2,80),role=data.optString("role");if(!Arrays.asList("tenant","landlord").contains(role))throw error(400,"Выберите роль");addUser(db,name,email,password(pass),role);}
            JSONObject account=one(db,"SELECT * FROM users WHERE email=?",email);if(account==null||!passwordMatches(pass,account.getString("password")))throw error(401,"Неверная почта или пароль");String session=random();db.delete("sessions","expires<?",new String[]{Long.toString(now())});db.execSQL("INSERT INTO sessions VALUES(?,?,?)",new Object[]{digest(session),account.getLong("id"),now()+7*86400});return Api.json("token",session,"user",publicUser(account));}
        if(method.equals("GET")&&path.equals("/me"))return Api.json("user",publicUser(user(db,token,false)));
        if(method.equals("POST")&&path.equals("/auth/logout")){user(db,token,false);db.delete("sessions","token_hash=?",new String[]{digest(token)});return Api.json("ok",true);}
        if(method.equals("GET")&&path.equals("/listings")){
            JSONObject account=user(db,token,true);long uid=account==null?0:account.getLong("id");List<String> where=new ArrayList<>(),args=new ArrayList<>();
            if(parameter(uri,"mine","").equals("1")){if(account==null)throw error(401,"Войдите в учетную запись");where.add("l.owner_id=?");args.add(Long.toString(uid));}else where.add("l.published=1");
            if(parameter(uri,"favorite","").equals("1")){if(account==null)throw error(401,"Войдите в учетную запись");where.add("EXISTS(SELECT 1 FROM favorites f WHERE f.listing_id=l.id AND f.user_id=?)");args.add(Long.toString(uid));}
            for(String key:new String[]{"q","city"}){String value=parameter(uri,key,"");if(!value.isEmpty()){where.add((key.equals("q")?"l.search_text":"l.city_key")+" LIKE ?");args.add("%"+normalized(value)+"%");}}
            String kind=parameter(uri,"property_type","all"),period=parameter(uri,"rent_period","all");if(!Arrays.asList("all","apartment","room","house").contains(kind)||!Arrays.asList("all","month","day").contains(period))throw error(400,"Проверьте фильтры");
            if(!kind.equals("all")){where.add("l.property_type=?");args.add(kind);}if(!period.equals("all")){where.add("l.rent_period=?");args.add(period);}
            for(String key:new String[]{"min_price","max_price"}){String value=parameter(uri,key,"");if(!value.isEmpty()){where.add("l.price"+(key.equals("min_price")?">=":"<=")+"?");args.add(Long.toString(integer(value,"Цена",0,100000000)));}}
            if(uri.getQueryParameter("rooms")!=null&&!parameter(uri,"rooms","").isEmpty()){long rooms=integer(parameter(uri,"rooms",""),"Комнаты",0,10);where.add("l.rooms=?");args.add(Long.toString(rooms));if(rooms==0)where.add("l.property_type='apartment'");}
            long offset=integer(parameter(uri,"offset","0"),"Страница",0,2000000);String condition=" WHERE "+String.join(" AND ",where);long total=scalar(db,"SELECT COUNT(*) FROM listings l"+condition,args.toArray(new String[0]));List<String> paged=new ArrayList<>(args);paged.add(Long.toString(offset));JSONArray found=many(db,LISTING+condition+" ORDER BY l.id DESC LIMIT 12 OFFSET ?",paged.toArray(new String[0])),items=new JSONArray();for(int i=0;i<found.length();i++)items.put(listing(db,found.getJSONObject(i),uid));
            return Api.json("items",items,"total",total,"offset",offset,"has_more",offset+items.length()<total,"external_snapshot_at",scalar(db,"SELECT MAX(observed_at) FROM listings"),"mode","local");}
        if(path.matches("/listings/\\d+")&&method.equals("GET")){JSONObject account=user(db,token,true);long uid=account==null?0:account.getLong("id");JSONObject value=one(db,LISTING+" WHERE l.id=?",uri.getLastPathSegment());if(value==null||value.optInt("published")==0&&value.optLong("owner_id")!=uid&&scalar(db,"SELECT COUNT(*) FROM requests WHERE listing_id=? AND tenant_id=?",value.optString("id"),Long.toString(uid))==0)throw error(404,"Объявление недоступно");return Api.json("listing",listing(db,value,uid));}
        if(method.equals("POST")&&path.equals("/listings")||method.equals("PATCH")&&path.matches("/listings/\\d+")){
            JSONObject account=user(db,token,false);long uid=account.getLong("id");if(!account.getString("role").equals("landlord"))throw error(403,"Публикация доступна арендодателю");long id;
            if(method.equals("PATCH")){JSONObject old=one(db,"SELECT * FROM listings WHERE id=? AND owner_id=?",uri.getLastPathSegment(),Long.toString(uid));if(old==null)throw error(404,"Ваше объявление не найдено");if(!old.optString("source_url").isEmpty())throw error(403,"Импортированное объявление изменяется в оригинале");for(java.util.Iterator<String> keys=data.keys();keys.hasNext();){String key=keys.next();old.put(key,data.get(key));}ContentValues values=fields(old);Object state=old.opt("published");if(!(state instanceof Boolean)&&!(state instanceof Number))throw error(400,"Некорректный статус публикации");long number=state instanceof Boolean?((Boolean)state?1:0):((Number)state).longValue();if(state instanceof Number&&((Number)state).doubleValue()!=number)throw error(400,"Некорректный статус публикации");if(number!=0&&number!=1)throw error(400,"Некорректный статус публикации");values.put("published",number);id=Long.parseLong(uri.getLastPathSegment());db.update("listings",values,"id=?",new String[]{Long.toString(id)});
            }else{ContentValues values=fields(data);values.put("owner_id",uid);values.put("created_at",now());id=db.insertOrThrow("listings",null,values);}return Api.json("listing",listing(db,one(db,LISTING+" WHERE l.id=?",Long.toString(id)),uid));}
        if(method.equals("POST")&&path.matches("/favorites/\\d+")){JSONObject account=user(db,token,false);String uid=account.optString("id"),id=uri.getLastPathSegment();if(scalar(db,"SELECT COUNT(*) FROM listings WHERE id=? AND published=1",id)==0)throw error(404,"Объявление недоступно");boolean exists=scalar(db,"SELECT COUNT(*) FROM favorites WHERE user_id=? AND listing_id=?",uid,id)>0;if(exists)db.delete("favorites","user_id=? AND listing_id=?",new String[]{uid,id});else db.execSQL("INSERT INTO favorites VALUES(?,?)",new Object[]{uid,id});return Api.json("favorite",!exists);}
        if(method.equals("GET")&&path.equals("/requests")){JSONObject account=user(db,token,false);JSONArray rows=many(db,REQUEST+" WHERE r.tenant_id=? OR l.owner_id=? ORDER BY r.id DESC",account.optString("id"),account.optString("id"));for(int i=0;i<rows.length();i++)rows.getJSONObject(i).remove("photo");return Api.json("items",rows);}
        if(method.equals("POST")&&path.equals("/requests")){JSONObject account=user(db,token,false);long uid=account.getLong("id"),lid=integer(data.opt("listing_id"),"Объект",1,Integer.MAX_VALUE);if(!account.getString("role").equals("tenant"))throw error(403,"Заявку может отправить арендатор");String note=text(data,"note","Сообщение",5,2000);JSONObject value=one(db,"SELECT * FROM listings WHERE id=? AND published=1",Long.toString(lid));if(value==null)throw error(404,"Объявление недоступно");if(!value.optString("source_url").isEmpty())throw error(409,"Это внешнее объявление. Свяжитесь с автором по ссылке на оригинал.");if(value.getLong("owner_id")==uid)throw error(400,"Нельзя отправить заявку себе");ContentValues values=new ContentValues();values.put("listing_id",lid);values.put("tenant_id",uid);values.put("status","pending");values.put("note",note);values.put("created_at",now());long id=db.insertOrThrow("requests",null,values);db.execSQL("INSERT INTO messages(request_id,sender_id,body,client_id,created_at) VALUES(?,?,?,?,?)",new Object[]{id,uid,note,"initial-"+random(),now()});return Api.json("request",requestFor(db,id,uid));}
        if(method.equals("PATCH")&&path.matches("/requests/\\d+")){JSONObject account=user(db,token,false);long uid=account.getLong("id"),id=Long.parseLong(uri.getLastPathSegment());JSONObject old=requestFor(db,id,uid);String next=data.optString("status"),state=old.getString("status");boolean owner=old.getLong("owner_id")==uid;
            boolean allowed=owner?(state.equals("pending")&&(next.equals("accepted")||next.equals("rejected")))||(state.equals("accepted")&&next.equals("completed")):(state.equals("pending")||state.equals("accepted"))&&next.equals("cancelled");if(!allowed)throw error(409,"Этот переход статуса недоступен");ContentValues update=new ContentValues();update.put("status",next);if(db.update("requests",update,"id=? AND status=?",new String[]{Long.toString(id),state})!=1)throw error(409,"Статус уже изменился");return Api.json("request",requestFor(db,id,uid));}
        if((method.equals("GET")||method.equals("POST"))&&path.matches("/requests/\\d+/messages")){JSONObject account=user(db,token,false);long uid=account.getLong("id"),id=Long.parseLong(uri.getPathSegments().get(1));JSONObject request=requestFor(db,id,uid);
            if(method.equals("POST")){if(!Arrays.asList("pending","accepted").contains(request.getString("status")))throw error(409,"Переписка по закрытой заявке доступна только для чтения");String body=text(data,"body","Сообщение",1,2000),client=text(data,"client_id","Идентификатор сообщения",8,100);JSONObject old=one(db,"SELECT * FROM messages WHERE sender_id=? AND client_id=?",Long.toString(uid),client);if(old!=null&&(old.getLong("request_id")!=id||!old.getString("body").equals(body)))throw error(409,"Идентификатор сообщения уже использован");if(old==null)db.execSQL("INSERT INTO messages(request_id,sender_id,body,client_id,created_at) VALUES(?,?,?,?,?)",new Object[]{id,uid,body,client,now()});}
            return Api.json("items",many(db,"SELECT m.*,u.name AS sender_name FROM messages m JOIN users u ON u.id=m.sender_id WHERE request_id=? ORDER BY m.id",Long.toString(id)),"request",request);}
        throw error(404,"Действие не найдено");
    }
}
