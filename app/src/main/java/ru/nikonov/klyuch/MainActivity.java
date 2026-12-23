package ru.nikonov.klyuch;

import android.app.*;
import android.content.*;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.*;
import android.text.*;
import android.text.method.PasswordTransformationMethod;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import android.util.Base64;
import org.json.*;
import java.io.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Native Android UI; operations use the selected local or remote store. */
public final class MainActivity extends Activity {
    Ui ui; Api api;
    LinearLayout root, top, nav;
    FrameLayout content;
    final ExecutorService worker=Executors.newSingleThreadExecutor();
    final Handler handler=new Handler(Looper.getMainLooper());
    int generation=0, selectedTab=0, pageOffset=0;
    String route="catalog",query="",city="Нижний Новгород",minPrice="",maxPrice="",roomFilter="",kindFilter="all",periodFilter="all";
    static final String[] KINDS={"all","apartment","room","house"},PERIODS={"all","month","day"};
    static final String[] KIND_NAMES={"Любое жильё","Квартиры и студии","Комнаты","Дома и коттеджи"},PERIOD_NAMES={"Любой срок","За месяц","Посуточно"};
    boolean mine=false,register=false;
    final ArrayDeque<String> history=new ArrayDeque<>();
    JSONObject currentListing, currentRequest;
    JSONArray chatItems=new JSONArray();
    EditText chatInput;
    TextView sendButton;
    String pendingChatId="",pendingChatBody="";
    String editorPhoto="";
    JSONObject editorDraft;
    final Map<String,EditText> editorFields=new LinkedHashMap<>();
    TextView photoButton;
    Spinner editorKind,editorPeriod;
    Runnable pollChat;
    Runnable searchTask;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);ui=new Ui(this);api=new Api(this);
        if(Build.VERSION.SDK_INT>=30)getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        root=ui.column();root.setBackgroundColor(Ui.BG);setContentView(root);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            if(Build.VERSION.SDK_INT>=30){android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars());root.setPadding(bars.left,bars.top,bars.right,bars.bottom);}
            else root.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });
        top=ui.column();root.addView(top,new LinearLayout.LayoutParams(-1,-2));
        content=new FrameLayout(this);root.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        nav=ui.row();root.addView(nav,new LinearLayout.LayoutParams(-1,-2));
        if(Build.VERSION.SDK_INT>=33)getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0,this::back);
        String initial="catalog";
        if(state!=null){
            query=state.getString("query","");city=state.getString("city","");minPrice=state.getString("min","");maxPrice=state.getString("max","");roomFilter=state.getString("rooms","");mine=state.getBoolean("mine",false);register=state.getBoolean("register",false);
            kindFilter=state.getString("kind","all");periodFilter=state.getString("period","all");
            initial=state.getString("route","catalog");
            try{if(state.containsKey("listing"))currentListing=new JSONObject(state.getString("listing"));if(state.containsKey("request"))currentRequest=new JSONObject(state.getString("request"));
                if(state.containsKey("editor"))editorDraft=new JSONObject(state.getString("editor"));
                if(state.getBoolean("draft_photo",false))try(InputStream input=openFileInput("editor-photo.txt")){ByteArrayOutputStream copy=new ByteArrayOutputStream();byte[] buffer=new byte[4096];int n;while((n=input.read(buffer))!=-1)copy.write(buffer,0,n);editorPhoto=new String(copy.toByteArray(),StandardCharsets.UTF_8);}
            }catch(Exception ignored){initial="catalog";}
        }
        show(initial,false);
    }
    String withoutPhoto(JSONObject object){try{JSONObject copy=new JSONObject(object.toString());copy.remove("photo");return copy.toString();}catch(Exception e){return "{}";}}
    @Override protected void onSaveInstanceState(Bundle out){super.onSaveInstanceState(out);out.putString("query",query);out.putString("city",city);out.putString("min",minPrice);out.putString("max",maxPrice);out.putString("rooms",roomFilter);out.putBoolean("mine",mine);out.putBoolean("register",register);out.putString("route",route);
        out.putString("kind",kindFilter);out.putString("period",periodFilter);
        if(currentListing!=null)out.putString("listing",withoutPhoto(currentListing));if(currentRequest!=null)out.putString("request",withoutPhoto(currentRequest));
        if(route.equals("editor")){
            JSONObject draft=new JSONObject();try{for(var field:editorFields.entrySet())draft.put(field.getKey(),value(field.getValue()));}catch(Exception ignored){}
            try{if(editorKind!=null)draft.put("property_type",KINDS[editorKind.getSelectedItemPosition()+1]);if(editorPeriod!=null)draft.put("rent_period",PERIODS[editorPeriod.getSelectedItemPosition()+1]);}catch(Exception ignored){}
            out.putString("editor",draft.toString());
            if(!editorPhoto.isEmpty())try(FileOutputStream file=openFileOutput("editor-photo.txt",MODE_PRIVATE)){file.write(editorPhoto.getBytes(StandardCharsets.UTF_8));out.putBoolean("draft_photo",true);}catch(Exception ignored){}
        }
    }
    @Override protected void onDestroy(){generation++;stopPoll();worker.shutdownNow();handler.removeCallbacksAndMessages(null);super.onDestroy();}
    @Override protected void onPause(){super.onPause();stopPoll();}
    @Override protected void onResume(){super.onResume();if("chat".equals(route)&&currentRequest!=null)startPoll();}
    // Android 13+ uses the native OnBackInvokedDispatcher registered in onCreate.
    // This override remains solely for older Android versions; AndroidX is not required.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){if(Build.VERSION.SDK_INT<33)back();else super.onBackPressed();}
    void back(){if(!history.isEmpty())show(history.pop(),false);else if(!"catalog".equals(route))show("catalog",false);else finish();}
    void toast(String message){Toast.makeText(this,message,Toast.LENGTH_LONG).show();}
    String value(EditText v){return v.getText().toString().trim();}
    String encode(String v){try{return URLEncoder.encode(v,"UTF-8");}catch(Exception e){throw new IllegalArgumentException(e);}}
    String collectedDate(long seconds){return new SimpleDateFormat("dd.MM.yyyy",new Locale("ru")).format(new Date(seconds*1000));}
    Spinner selector(LinearLayout parent,String label,String[] names,int selected){ui.add(parent,ui.label(label),14);Spinner spinner=new Spinner(this);spinner.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,names));spinner.setSelection(Math.max(0,selected));ui.add(parent,spinner,5);return spinner;}
    void openOriginal(JSONObject listing){try{Uri uri=Uri.parse(listing.optString("source_url"));String host=uri.getHost();if(!"https".equals(uri.getScheme())||!Arrays.asList("nn.move.ru","www.gipernn.ru","nn.sutochno.ru").contains(host))throw new IllegalArgumentException();startActivity(new Intent(Intent.ACTION_VIEW,uri));}catch(Exception e){toast("Не удалось открыть оригинал объявления");}}
    String status(String s){return switch(s){case "pending"->"На рассмотрении";case "accepted"->"Принята";case "rejected"->"Отклонена";case "cancelled"->"Отменена";case "completed"->"Завершена";default->s;};}
    void hideKeyboard(){((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(),0);root.clearFocus();}
    void stopPoll(){if(pollChat!=null)handler.removeCallbacks(pollChat);pollChat=null;}
    void show(String name,boolean remember){
        if(remember)history.push(route);generation++;stopPoll();hideKeyboard();sending=false;pageOffset=0;route=name;
        content.removeAllViews();top.removeAllViews();nav.removeAllViews();
        switch(name){case "catalog"->catalog(false);case "favorites"->catalog(true);case "requests"->requests();case "profile"->profile();case "login"->login();case "detail"->detail();case "editor"->editor();case "chat"->chat();default->catalog(false);}
    }
    void title(String name,String subtitle,boolean back){
        LinearLayout row=ui.row();row.setPadding(ui.dp(22),ui.dp(18),ui.dp(22),ui.dp(12));
        if(back){TextView b=ui.button("‹",false,this::back);b.setTextSize(25);row.addView(b,new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));}
        LinearLayout names=ui.column();if(back)names.setPadding(ui.dp(12),0,0,0);
        names.addView(ui.text(name,back?22:27,Ui.INK,true));
        if(!subtitle.isEmpty())ui.add(names,ui.label(subtitle),3);
        row.addView(names,new LinearLayout.LayoutParams(0,-2,1));top.addView(row);
    }
    void navigation(int tab){
        selectedTab=tab;nav.setBackgroundColor(Ui.WHITE);nav.setPadding(ui.dp(8),ui.dp(7),ui.dp(8),ui.dp(7));
        String[] icons={"⌂","♡","▤","◯"},names={"Поиск","Избранное","Заявки","Профиль"},routes={"catalog","favorites","requests","profile"};
        for(int i=0;i<4;i++){final int index=i;LinearLayout item=ui.column();item.setGravity(Gravity.CENTER);item.setPadding(0,ui.dp(4),0,ui.dp(4));
            TextView icon=ui.text(icons[i],23,i==tab?Ui.TEAL:Ui.MUTED,true);icon.setGravity(Gravity.CENTER);item.addView(icon);
            TextView label=ui.text(names[i],10,i==tab?Ui.TEAL:Ui.MUTED,i==tab);label.setGravity(Gravity.CENTER);item.addView(label);
            item.setContentDescription(names[i]);item.setBackground(ui.shape(i==tab?Ui.SOFT:Ui.WHITE,13));
            item.setOnClickListener(v->{history.clear();mine=false;show(routes[index],false);});nav.addView(item,new LinearLayout.LayoutParams(0,ui.dp(58),1));
        }
    }
    LinearLayout page(){
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setClipToPadding(false);
        LinearLayout body=ui.column();body.setPadding(ui.dp(22),ui.dp(8),ui.dp(22),ui.dp(26));scroll.addView(body);content.addView(scroll,new FrameLayout.LayoutParams(-1,-1));return body;
    }
    void loading(LinearLayout parent){ProgressBar progress=new ProgressBar(this);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(ui.dp(32),ui.dp(32));p.gravity=Gravity.CENTER;p.topMargin=ui.dp(30);parent.addView(progress,p);}
    void empty(LinearLayout parent,String heading,String message,Runnable retry){
        LinearLayout box=ui.card();box.addView(ui.text(heading,20,Ui.INK,true));ui.add(box,ui.label(message),10);
        if(retry!=null)ui.add(box,ui.button("Попробовать ещё раз",false,retry),18);ui.add(parent,box,16);
    }
    void needLogin(String heading){title(heading,"Личное пространство",false);navigation(selectedTab);LinearLayout body=page();
        empty(body,"Сохраните то, что нравится","Войдите, чтобы сохранять объявления, отправлять заявки и общаться с арендодателями.",null);
        ui.add(body,ui.button("Войти или зарегистрироваться",true,()->show("login",true)),20);
    }
    interface Task {JSONObject run() throws Exception;}
    void call(Task task,Consumer<JSONObject> success,Consumer<String> failure){
        int stamp=generation;
        worker.execute(()->{try{JSONObject result=task.run();handler.post(()->{if(!isFinishing()&&stamp==generation)success.accept(result);});}
            catch(Exception e){handler.post(()->{if(!isFinishing()&&stamp==generation){
                if(e instanceof Api.ApiException error&&error.status==401&&api.signedIn()){
                    api.clearSession();toast("Сессия истекла. Войдите снова.");show("login",false);
                }else failure.accept(e.getMessage()==null?"Не удалось выполнить действие":e.getMessage());
            }});}});
    }
    void request(String method,String path,JSONObject data,Consumer<JSONObject> done){call(()->api.request(method,path,data),done,this::toast);}

    void catalog(boolean favorites){
        selectedTab=mine?3:favorites?1:0;
        if(favorites&&!api.signedIn()){needLogin("Избранное");return;}
        title(mine?"Мои объявления":favorites?"Избранное":"Кварта",mine?"Управляйте своими объектами":favorites?"Места, к которым хочется вернуться":"Жильё для вашей жизни",mine);
        navigation(selectedTab);
        LinearLayout body=page();
        if(!favorites&&!mine){
            LinearLayout hero=ui.column();hero.addView(ui.text("Найдите место,\nкоторое станет домом",28,Ui.INK,true));
            ui.add(hero,ui.label(api.isLocal()?"Автономный каталог · квартиры, комнаты и дома":"Квартиры, комнаты и дома · на месяц и посуточно"),10);ui.add(body,hero,5);
            EditText search=ui.input("Город, улица или название",InputType.TYPE_CLASS_TEXT);search.setText(query);ui.add(body,search,20);
            LinearLayout filterRow=ui.row();TextView location=ui.button(city.isEmpty()?"Все города ⌄":city+" ⌄",false,()->chooseCity());
            filterRow.addView(location,new LinearLayout.LayoutParams(0,-2,1));TextView filter=ui.button("Фильтры",false,this::filters);
            LinearLayout.LayoutParams fp=new LinearLayout.LayoutParams(-2,-2);fp.leftMargin=ui.dp(10);filterRow.addView(filter,fp);ui.add(body,filterRow,10);
            LinearLayout list=ui.column();ui.add(body,list,18);loadListings(list,false);
            search.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int st,int count,int after){}public void onTextChanged(CharSequence s,int st,int before,int count){
                query=s.toString();pageOffset=0;if(searchTask!=null)handler.removeCallbacks(searchTask);searchTask=()->{if(route.equals("catalog"))loadListings(list,false);};handler.postDelayed(searchTask,350);
            }public void afterTextChanged(Editable e){}});
        }else{
            if(mine)ui.add(body,ui.button("＋ Новое объявление",true,()->{currentListing=null;editorPhoto="";show("editor",true);}),4);
            LinearLayout list=ui.column();ui.add(body,list,12);loadListings(list,favorites);
        }
    }
    int listingRequest=0;
    void loadListings(LinearLayout list,boolean favorites){
        int fetch=++listingRequest;list.removeAllViews();loading(list);
        String path="/listings?"+(mine?"mine=1":favorites?"favorite=1":"q="+encode(query)+"&city="+encode(city));
        path+="&rent_period="+(mine||favorites?"all":periodFilter)+"&property_type="+(mine||favorites?"all":kindFilter);
        if(!mine&&!favorites){if(!minPrice.isEmpty())path+="&min_price="+encode(minPrice);if(!maxPrice.isEmpty())path+="&max_price="+encode(maxPrice);if(!roomFilter.isEmpty())path+="&rooms="+encode(roomFilter);}
        String endpoint=path+"&offset="+pageOffset;
        call(()->api.request("GET",endpoint,null),result->{if(fetch!=listingRequest)return;list.removeAllViews();JSONArray items=result.optJSONArray("items");
            if(items==null||items.length()==0){empty(list,favorites?"Здесь будут ваши находки":"Пока нет объявлений",favorites?"Нажмите на сердечко в карточке объекта.":mine?"Опубликуйте первый объект и получайте заявки.":"Попробуйте другой город или измените фильтры.",null);return;}
            ui.add(list,ui.label((mine?"Ваши объекты":favorites?"Сохранённые объекты":"Подобрано для вас")+" · "+result.optInt("total",items.length())),0);
            if(!mine&&pageOffset==0&&result.optLong("external_snapshot_at")>0)ui.add(list,ui.label("Объявления с сайтов · сбор "+collectedDate(result.optLong("external_snapshot_at"))+". Актуальность уточняйте в оригинале."),8);
            for(int i=0;i<items.length();i++)listingCard(list,items.optJSONObject(i));
            if(pageOffset>0||result.optBoolean("has_more")){
                LinearLayout paging=ui.row();
                if(pageOffset>0){TextView prev=ui.button("← Назад",false,()->{pageOffset=Math.max(0,pageOffset-12);loadListings(list,favorites);});paging.addView(prev,new LinearLayout.LayoutParams(0,-2,1));}
                if(result.optBoolean("has_more")){TextView next=ui.button("Следующие →",false,()->{pageOffset+=12;loadListings(list,favorites);});paging.addView(next,new LinearLayout.LayoutParams(0,-2,1));}
                ui.add(list,paging,20);
            }
        },error->{if(fetch!=listingRequest)return;list.removeAllViews();empty(list,api.isLocal()?"Не удалось загрузить каталог":"Нет подключения",error,()->loadListings(list,favorites));ui.add(list,ui.button(api.isLocal()?"О локальном режиме":"Настроить подключение",false,this::serverSettings),12);});
    }
    void listingCard(LinearLayout list,JSONObject item){
        LinearLayout card=ui.column();card.setBackground(ui.shape(Ui.WHITE,20));card.setClipToOutline(true);card.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        card.addView(ui.image(item,180));LinearLayout info=ui.column();info.setPadding(ui.dp(17),ui.dp(15),ui.dp(17),ui.dp(16));
        LinearLayout price=ui.row();price.addView(ui.text(Ui.money(item.optInt("price")),23,Ui.INK,true),new LinearLayout.LayoutParams(0,-2,1));
        TextView heart=ui.button(item.optBoolean("favorite")?"♥":"♡",false,()->{
            if(!api.signedIn()){show("login",true);return;}
            request("POST","/favorites/"+item.optInt("id"),Api.json(),r->{try{item.put("favorite",r.optBoolean("favorite"));}catch(Exception ignored){}show(route,false);});
        });heart.setContentDescription(item.optBoolean("favorite")?"Убрать из избранного":"Добавить в избранное");price.addView(heart,new LinearLayout.LayoutParams(ui.dp(48),ui.dp(44)));info.addView(price);
        ui.add(info,ui.label("за "+Ui.period(item)),0);ui.add(info,ui.text(item.optString("title"),17,Ui.INK,true),10);ui.add(info,ui.label(Ui.rooms(item)),5);ui.add(info,ui.label(item.optString("city")+" · "+item.optString("address").split(" · ")[0]),5);
        if(item.optBoolean("external"))ui.add(info,ui.pill("Источник: "+item.optString("source_name"),true),10);
        if(item.optBoolean("is_demo"))ui.add(info,ui.pill("Демонстрационный объект",false),10);
        if(mine)ui.add(info,ui.pill(item.optBoolean("published")?"Опубликовано":"Снято с публикации",item.optBoolean("published")),12);
        card.addView(info);card.setOnClickListener(v->{currentListing=item;show("detail",true);});ui.add(list,card,16);
    }
    void chooseCity(){String[] cities={"Все города","Нижний Новгород","Москва","Казань","Другой город"};new AlertDialog.Builder(this).setTitle("Где ищем жильё?").setItems(cities,(d,index)->{
        if(index==4){EditText input=ui.input("Город",InputType.TYPE_CLASS_TEXT);new AlertDialog.Builder(this).setTitle("Город").setView(input).setPositiveButton("Найти",(a,b)->{city=value(input);show("catalog",false);}).setNegativeButton("Отмена",null).show();}
        else{city=index==0?"":cities[index];show("catalog",false);}
    }).show();}
    void filters(){LinearLayout box=ui.column();box.setPadding(ui.dp(22),0,ui.dp(22),ui.dp(10));EditText min=ui.field(box,"Цена от, ₽",minPrice,InputType.TYPE_CLASS_NUMBER),max=ui.field(box,"Цена до, ₽",maxPrice,InputType.TYPE_CLASS_NUMBER);
        Spinner kind=selector(box,"Вид жилья",KIND_NAMES,Arrays.asList(KINDS).indexOf(kindFilter));
        Spinner period=selector(box,"Срок аренды / единица цены",PERIOD_NAMES,Arrays.asList(PERIODS).indexOf(periodFilter));
        Spinner rooms=new Spinner(this);rooms.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,new String[]{"Любое число комнат","Студия","1 комната","2 комнаты","3 комнаты","4 комнаты"}));rooms.setSelection(roomFilter.isEmpty()?0:Integer.parseInt(roomFilter)+1);ui.add(box,rooms,14);
        ScrollView filtersScroll=new ScrollView(this);filtersScroll.addView(box);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Подберите под себя").setView(filtersScroll).setPositiveButton("Показать",null).setNeutralButton("Сбросить",(d,w)->{minPrice="";maxPrice="";roomFilter="";kindFilter="all";periodFilter="all";show("catalog",false);}).setNegativeButton("Отмена",null).create();dialog.show();dialog.getButton(-1).setOnClickListener(v->{
            try{long lo=value(min).isEmpty()?0:Long.parseLong(value(min)),hi=value(max).isEmpty()?100000000:Long.parseLong(value(max));if(lo>hi||hi>100000000)throw new Exception();}
            catch(Exception e){toast("Проверьте диапазон цены");return;}
            if((!value(min).isEmpty()||!value(max).isEmpty())&&period.getSelectedItemPosition()==0){toast("Выберите цену за месяц или за сутки");return;}
            kindFilter=KINDS[kind.getSelectedItemPosition()];periodFilter=PERIODS[period.getSelectedItemPosition()];
            minPrice=value(min);maxPrice=value(max);roomFilter=rooms.getSelectedItemPosition()==0?"":String.valueOf(rooms.getSelectedItemPosition()-1);dialog.dismiss();show("catalog",false);
        });}

    void detail(){if(currentListing==null){show("catalog",false);return;}title("Об объекте","Аренда жилья",true);LinearLayout body=page();loading(body);
        call(()->api.request("GET","/listings/"+currentListing.optInt("id"),null),r->{currentListing=r.optJSONObject("listing");body.removeAllViews();JSONObject item=currentListing;
            LinearLayout image=ui.column();image.setBackground(ui.shape(Ui.WHITE,20));image.setClipToOutline(true);image.setOutlineProvider(ViewOutlineProvider.BACKGROUND);image.addView(ui.image(item,230));body.addView(image);
            ui.add(body,ui.text(item.optString("title"),26,Ui.INK,true),20);ui.add(body,ui.label(item.optString("city")+", "+item.optString("address")),9);
            LinearLayout price=ui.card();price.addView(ui.text(Ui.money(item.optInt("price"))+" / "+Ui.period(item),25,Ui.TEAL,true));ui.add(price,ui.label(Ui.rooms(item)),8);ui.add(body,price,20);
            if(!item.optString("floor_label").isEmpty())ui.add(body,ui.label("Этаж: "+item.optString("floor_label")),12);
            if(!item.optString("price_note").isEmpty())ui.add(body,ui.label(item.optString("price_note")),10);
            ui.add(body,ui.text("Об объекте",20,Ui.INK,true),24);ui.add(body,ui.text(item.optString("description"),15,Ui.MUTED,false),9);
            if(item.optBoolean("external")){
                LinearLayout source=ui.card();source.addView(ui.text(item.optString("source_name"),18,Ui.INK,true));
                ui.add(source,ui.label("Собрано "+collectedDate(item.optLong("observed_at"))+" · разовый импорт"),7);
                if(!item.optString("source_updated_at").isEmpty())ui.add(source,ui.label("Дата в источнике: "+item.optString("source_updated_at")),7);
                ui.add(source,ui.label("Фотографии, контакты автора и условия — на сайте объявления."),10);
                ui.add(source,ui.button("Открыть на "+item.optString("source_name")+" ↗",true,()->openOriginal(item)),15);ui.add(body,source,22);return;
            }
            LinearLayout owner=ui.card();owner.addView(ui.label("Арендодатель"));ui.add(owner,ui.text(item.optString("owner_name"),18,Ui.INK,true),5);ui.add(body,owner,22);
            if(api.userId()==item.optInt("owner_id")){
                ui.add(body,ui.button("Редактировать объявление",true,()->{editorPhoto=item.optString("photo");show("editor",true);}),22);
                ui.add(body,ui.button(item.optBoolean("published")?"Снять с публикации":"Опубликовать снова",false,()->request("PATCH","/listings/"+item.optInt("id"),Api.json("published",!item.optBoolean("published")),x->{toast("Объявление обновлено");show("detail",false);})),10);
            }else if(!item.optBoolean("published"))empty(body,"Объявление снято","Новые заявки больше не принимаются.",null);
            else if(!api.signedIn())ui.add(body,ui.button("Войти и связаться",true,()->show("login",true)),22);
            else if(!api.landlord())ui.add(body,ui.button("Оставить заявку",true,()->apply(item)),22);
            else ui.add(body,ui.label("Для отправки заявки войдите как арендатор."),20);
        },error->{body.removeAllViews();empty(body,"Объект недоступен",error,()->show("detail",false));});
    }
    void apply(JSONObject item){EditText note=ui.input("Представьтесь и предложите время просмотра",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);note.setSingleLine(false);note.setMinLines(3);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Заявка на просмотр и аренду").setMessage(api.isLocal()?"Заявка сохранится на этом устройстве. Для демонстрации ответа переключитесь на локальный аккаунт автора объявления.":"Сообщение получит владелец объекта.").setView(note).setPositiveButton("Отправить",null).setNegativeButton("Отмена",null).create();dialog.show();
        dialog.getButton(-1).setOnClickListener(v->{if(value(note).length()<5){note.setError("Напишите не менее 5 символов");return;}dialog.getButton(-1).setEnabled(false);
            call(()->api.request("POST","/requests",Api.json("listing_id",item.optInt("id"),"note",value(note))),r->{dialog.dismiss();currentRequest=r.optJSONObject("request");toast("Заявка отправлена");show("chat",true);},e->{dialog.getButton(-1).setEnabled(true);toast(e);});
        });}

    void requests(){selectedTab=2;if(!api.signedIn()){needLogin("Мои заявки");return;}title(api.landlord()?"Входящие заявки":"Мои заявки","Договоритесь о следующем шаге",false);navigation(2);LinearLayout body=page();loading(body);
        call(()->api.request("GET","/requests",null),r->{body.removeAllViews();ui.add(body,ui.button("Обновить список",false,()->show("requests",false)),0);JSONArray items=r.optJSONArray("items");if(items==null||items.length()==0){empty(body,"Пока без заявок",api.landlord()?"Здесь появятся обращения по вашим объектам.":"Найдите квартиру и напишите её владельцу.",null);return;}
            for(int i=0;i<items.length();i++){JSONObject item=items.optJSONObject(i);LinearLayout card=ui.card();card.addView(ui.pill(status(item.optString("status")),"accepted".equals(item.optString("status"))));
                ui.add(card,ui.text(item.optString("title"),19,Ui.INK,true),13);ui.add(card,ui.label(Ui.money(item.optInt("price"))+" / "+Ui.period(item)+" · "+item.optString("city")),6);
                ui.add(card,ui.label(api.landlord()?"От: "+item.optString("tenant_name"):"Владелец: "+item.optString("owner_name")),10);
                ui.add(card,ui.text(item.optString("note"),14,Ui.MUTED,false),10);ui.add(card,ui.button("Открыть переписку →",false,()->{currentRequest=item;show("chat",true);}),16);ui.add(body,card,14);
            }
        },e->{body.removeAllViews();empty(body,"Не удалось загрузить заявки",e,()->show("requests",false));});
    }

    void chat(){if(currentRequest==null){show("requests",false);return;}title(api.isLocal()?"Локальная переписка":"Переписка",currentRequest.optString("title"),true);LinearLayout body=ui.column();body.setPadding(ui.dp(22),ui.dp(6),ui.dp(22),ui.dp(16));content.addView(body,new FrameLayout.LayoutParams(-1,-1));
        LinearLayout controls=ui.column();body.addView(controls,new LinearLayout.LayoutParams(-1,-2));
        ScrollView scroll=new ScrollView(this);LinearLayout messages=ui.column();messages.setPadding(0,ui.dp(14),0,ui.dp(14));scroll.addView(messages);body.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));loading(messages);
        LinearLayout compose=ui.row();chatInput=ui.input("Ваше сообщение",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);compose.addView(chatInput,new LinearLayout.LayoutParams(0,-2,1));
        TextView send=ui.button("↑",true,()->sendChat(messages,scroll,controls));sendButton=send;send.setContentDescription("Отправить сообщение");LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(ui.dp(50),ui.dp(52));p.leftMargin=ui.dp(8);compose.addView(send,p);body.addView(compose);
        loadChat(messages,scroll,controls,true);pollChat=new Runnable(){public void run(){if(!route.equals("chat"))return;loadChat(messages,scroll,controls,false);handler.postDelayed(this,4500);}};handler.postDelayed(pollChat,4500);
    }
    void startPoll(){if(pollChat!=null){handler.removeCallbacks(pollChat);handler.postDelayed(pollChat,1000);}else if(route.equals("chat"))show("chat",false);}
    void loadChat(LinearLayout messages,ScrollView scroll,LinearLayout controls,boolean initial){
        int ident=currentRequest.optInt("id");
        call(()->api.request("GET","/requests/"+ident+"/messages",null),r->{
            JSONArray items=r.optJSONArray("items");JSONObject req=r.optJSONObject("request");if(req!=null){currentRequest=req;renderRequestControls(controls);}
            if(items==null)return;boolean changed=initial||!items.toString().equals(chatItems.toString());chatItems=items;
            if(changed){renderMessages(messages);scroll.post(()->scroll.fullScroll(View.FOCUS_DOWN));}
        },e->{if(initial){messages.removeAllViews();empty(messages,"Переписка недоступна",e,()->show("chat",false));}else toast(e);});
    }
    void renderRequestControls(LinearLayout controls){controls.removeAllViews();JSONObject req=currentRequest;String state=req.optString("status");controls.addView(ui.pill(status(state),state.equals("accepted")));
        boolean owner=api.userId()==req.optInt("owner_id");LinearLayout actions=ui.row();
        if(owner&&state.equals("pending")){actionButton(actions,"Принять",true,"accepted");actionButton(actions,"Отклонить",false,"rejected");}
        else if(owner&&state.equals("accepted"))actionButton(actions,"Завершить заявку",true,"completed");
        else if(!owner&&(state.equals("pending")||state.equals("accepted")))actionButton(actions,"Отменить заявку",false,"cancelled");
        if(actions.getChildCount()>0)ui.add(controls,actions,10);
        boolean writable=state.equals("pending")||state.equals("accepted");chatInput.setEnabled(writable&&!sending);sendButton.setEnabled(writable&&!sending);sendButton.setAlpha(writable?1f:0.4f);chatInput.setHint(writable?"Ваше сообщение":"Заявка закрыта · только чтение");
    }
    void actionButton(LinearLayout row,String title,boolean primary,String status){TextView b=ui.button(title,primary,()->new AlertDialog.Builder(this).setTitle(title+"?").setMessage("Изменение увидят оба участника заявки.").setPositiveButton("Подтвердить",(d,w)->request("PATCH","/requests/"+currentRequest.optInt("id"),Api.json("status",status),r->{currentRequest=r.optJSONObject("request");show("chat",false);})).setNegativeButton("Отмена",null).show());LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.setMargins(0,0,ui.dp(6),0);row.addView(b,p);}
    void renderMessages(LinearLayout parent){parent.removeAllViews();
        for(int i=0;i<chatItems.length();i++){JSONObject item=chatItems.optJSONObject(i);boolean own=item.optInt("sender_id")==api.userId();LinearLayout bubble=ui.column();bubble.setPadding(ui.dp(15),ui.dp(12),ui.dp(15),ui.dp(12));bubble.setBackground(ui.shape(own?Ui.TEAL:Ui.WHITE,17));
            bubble.addView(ui.text(item.optString("body"),15,own?Ui.WHITE:Ui.INK,false));String time=new SimpleDateFormat("dd.MM · HH:mm",new Locale("ru")).format(new Date(item.optLong("created_at")*1000));ui.add(bubble,ui.text((own?"Вы":item.optString("sender_name"))+" · "+time,10,own?0xffc4ded8:Ui.MUTED,false),7);
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=ui.dp(10);p.leftMargin=ui.dp(own?38:0);p.rightMargin=ui.dp(own?0:38);parent.addView(bubble,p);
        }
    }
    boolean sending=false;
    void sendChat(LinearLayout messages,ScrollView scroll,LinearLayout controls){String body=value(chatInput);if(body.isEmpty()||sending)return;
        if(!body.equals(pendingChatBody)||pendingChatId.isEmpty()){pendingChatBody=body;pendingChatId=UUID.randomUUID().toString();}
        sending=true;chatInput.setEnabled(false);sendButton.setEnabled(false);String id=pendingChatId;int requestId=currentRequest.optInt("id");
        call(()->api.request("POST","/requests/"+requestId+"/messages",Api.json("body",body,"client_id",id)),r->{sending=false;pendingChatId="";pendingChatBody="";chatInput.setText("");renderRequestControls(controls);chatItems=r.optJSONArray("items");renderMessages(messages);scroll.post(()->scroll.fullScroll(View.FOCUS_DOWN));},e->{sending=false;renderRequestControls(controls);toast(e);});
    }

    void profile(){selectedTab=3;title("Профиль","Ваше пространство в приложении «Кварта»",false);navigation(3);LinearLayout body=page();
        LinearLayout card=ui.card();
        if(api.signedIn()){JSONObject user=api.user();card.addView(ui.text(user.optString("name"),24,Ui.INK,true));ui.add(card,ui.label(user.optString("email")),7);ui.add(card,ui.pill(api.landlord()?"Арендодатель":"Арендатор",true),15);body.addView(card);
            if(api.landlord()){ui.add(body,ui.button("＋ Разместить объявление",true,()->{currentListing=null;editorPhoto="";show("editor",true);}),22);ui.add(body,ui.button("Мои объявления",false,()->{mine=true;show("catalog",true);}),10);}
            ui.add(body,ui.button("Мои заявки и переписка",false,()->show("requests",true)),10);
            ui.add(body,ui.button("Выйти из аккаунта",false,()->call(()->api.request("POST","/auth/logout",Api.json()),r->localLogout(),e->localLogout())),22);
        }else{card.addView(ui.text("Найдём ваш новый дом",23,Ui.INK,true));ui.add(card,ui.label("Войдите, чтобы сохранять объекты и общаться с владельцами."),10);body.addView(card);ui.add(body,ui.button("Войти или зарегистрироваться",true,()->show("login",true)),20);}
        ui.add(body,ui.button(api.isLocal()?"О локальном режиме":"Подключение к серверу",false,this::serverSettings),24);ui.add(body,ui.label("Кварта · версия "+BuildConfig.VERSION_NAME+(api.isLocal()?"\nДанные и аккаунты хранятся только на этом устройстве. Обмена между устройствами пока нет.":"\nУчебный проект по аренде недвижимости")),25);
    }
    void login(){title(register?"Создать аккаунт":"С возвращением",register?"Первый шаг к новому дому":"Рады видеть вас в приложении «Кварта»",true);LinearLayout body=page();
        if(api.isLocal())ui.add(body,ui.label("Локальный аккаунт этого устройства. Синхронизация с другими телефонами пока не подключена."),0);
        EditText name=register?ui.field(body,"Как к вам обращаться","",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_WORDS):null;
        EditText email=ui.field(body,"Электронная почта","",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        EditText password=ui.field(body,"Пароль · от 8 символов","",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);password.setTransformationMethod(PasswordTransformationMethod.getInstance());
        RadioGroup role=new RadioGroup(this);role.setOrientation(RadioGroup.HORIZONTAL);RadioButton tenant=new RadioButton(this);tenant.setId(View.generateViewId());tenant.setText("Ищу жильё");RadioButton owner=new RadioButton(this);owner.setId(View.generateViewId());owner.setText("Сдаю жильё");role.addView(tenant);role.addView(owner);role.check(tenant.getId());if(register)ui.add(body,role,18);
        TextView error=ui.text("",14,0xffad4141,false);ui.add(body,error,12);
        TextView submit=ui.button(register?"Зарегистрироваться":"Войти",true,()->{});ui.add(body,submit,8);
        submit.setOnClickListener(v->{if(value(email).isEmpty()){email.setError("Укажите почту");return;}if(value(password).length()<8){password.setError("Не менее 8 символов");return;}if(register&&value(name).length()<2){name.setError("Укажите имя");return;}
            submit.setEnabled(false);error.setText("");hideKeyboard();JSONObject data=Api.json("email",value(email),"password",value(password));
            if(register){try{data.put("name",value(name));data.put("role",role.getCheckedRadioButtonId()==owner.getId()?"landlord":"tenant");}catch(Exception ignored){}}
            authenticate(data,submit,error);
        });
        ui.add(body,ui.button(register?"Уже есть аккаунт? Войти":"Впервые здесь? Регистрация",false,()->{register=!register;show("login",false);}),10);
        if(!register&&api.isLocal()){ui.add(body,ui.label("Демонстрационные аккаунты этого устройства"),28);
            ui.add(body,ui.button("Попробовать как арендатор",false,()->{submit.setEnabled(false);authenticate(Api.json("email","tenant@demo.local","password","Demo2026!"),submit,error);}),10);
            ui.add(body,ui.button("Попробовать как арендодатель",false,()->{submit.setEnabled(false);authenticate(Api.json("email","owner@demo.local","password","Demo2026!"),submit,error);}),9);
        }ui.add(body,ui.button(api.isLocal()?"О локальном режиме":"Проверить подключение",false,this::serverSettings),20);
    }
    void localLogout(){api.clearSession();history.clear();show("profile",false);}
    void authenticate(JSONObject data,TextView submit,TextView error){
        String path=register?"/auth/register":"/auth/login";
        call(()->api.request("POST",path,data),r->{try{api.saveSession(r);}catch(Exception e){error.setText("Не удалось сохранить сеанс");submit.setEnabled(true);return;}history.clear();mine=false;register=false;show("catalog",false);toast("Вы вошли в приложение «Кварта»");},e->{submit.setEnabled(true);error.setText(e);});
    }
    void serverSettings(){if(api.isLocal()){new AlertDialog.Builder(this).setTitle("Автономный режим").setMessage("Каталог, избранное и ваши объявления доступны без сервера. Локальные аккаунты, заявки и переписка хранятся на этом устройстве.\n\nДля связи по внешнему объявлению откройте оригинал на сайте источника. Для этого потребуется интернет.\n\nКаталог собран 2 декабря 2026 года. Проверяйте цену и доступность в оригинале.\n\nУдаление данных приложения удалит ваши локальные записи.").setPositiveButton("Понятно",null).show();return;}LinearLayout box=ui.column();box.setPadding(ui.dp(22),0,ui.dp(22),ui.dp(12));EditText input=ui.field(box,"Адрес сервера",api.baseUrl(),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        ui.add(box,ui.label("Для эмулятора: http://10.0.2.2:8765\nДля телефона через USB и adb reverse: http://127.0.0.1:8765\nДля удалённого сервера используйте HTTPS. Смена сервера завершает текущий сеанс."),12);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Подключение").setView(box).setPositiveButton("Сохранить",null).setNegativeButton("Отмена",null).create();dialog.show();dialog.getButton(-1).setOnClickListener(v->{try{api.setBaseUrl(value(input));dialog.dismiss();toast("Адрес сохранён");history.clear();show("catalog",false);}catch(Exception e){input.setError(e.getMessage());}});
    }

    void editor(){if(!api.signedIn()||!api.landlord()){show("login",false);return;}boolean edit=currentListing!=null;JSONObject item=edit?currentListing:new JSONObject();
        title(edit?"Редактировать":"Новое объявление","Расскажите о вашем объекте",true);LinearLayout body=page();
        if(editorDraft!=null){item=editorDraft;editorDraft=null;}editorFields.clear();
        editorKind=selector(body,"Вид жилья",Arrays.copyOfRange(KIND_NAMES,1,KIND_NAMES.length),Arrays.asList(KINDS).indexOf(item.optString("property_type","apartment"))-1);
        editorPeriod=selector(body,"Период цены",Arrays.copyOfRange(PERIOD_NAMES,1,PERIOD_NAMES.length),Arrays.asList(PERIODS).indexOf(item.optString("rent_period","month"))-1);
        EditText title=ui.field(body,"Заголовок",item.optString("title"),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        EditText place=ui.field(body,"Город",item.optString("city","Нижний Новгород"),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        EditText address=ui.field(body,"Адрес и район",item.optString("address"),InputType.TYPE_CLASS_TEXT);
        EditText price=ui.field(body,"Стоимость за выбранный период, ₽",item.has("price")?item.optString("price"):"",InputType.TYPE_CLASS_NUMBER);
        EditText rooms=ui.field(body,"Комнат · 0 для студии",item.has("rooms")?item.optString("rooms"):"1",InputType.TYPE_CLASS_NUMBER);
        EditText area=ui.field(body,"Площадь, м²",item.has("area")?item.optString("area"):"",InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText description=ui.field(body,"Описание и условия",item.optString("description"),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);description.setSingleLine(false);description.setMinLines(4);
        editorFields.put("title",title);editorFields.put("city",place);editorFields.put("address",address);editorFields.put("price",price);editorFields.put("rooms",rooms);editorFields.put("area",area);editorFields.put("description",description);
        photoButton=ui.button(editorPhoto.isEmpty()?"＋ Добавить фотографию":"✓ Фотография добавлена · заменить",false,()->{
            editorDraft=Api.json("title",value(title),"city",value(place),"address",value(address),"price",value(price),"rooms",value(rooms),"area",value(area),"description",value(description));
            try{editorDraft.put("property_type",KINDS[editorKind.getSelectedItemPosition()+1]);editorDraft.put("rent_period",PERIODS[editorPeriod.getSelectedItemPosition()+1]);}catch(Exception ignored){}
            Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT);intent.setType("image/*");intent.addCategory(Intent.CATEGORY_OPENABLE);startActivityForResult(intent,701);
        });ui.add(body,photoButton,20);
        TextView error=ui.text("",14,0xffad4141,false);ui.add(body,error,10);TextView save=ui.button(edit?"Сохранить изменения":"Опубликовать объявление",true,()->{});ui.add(body,save,15);
        save.setOnClickListener(v->{try{
            if(value(title).length()<5){title.setError("Не менее 5 символов");return;}if(value(place).length()<2){place.setError("Укажите город");return;}if(value(address).length()<5){address.setError("Укажите адрес");return;}
            if(value(description).length()<10){description.setError("Расскажите об объекте подробнее");return;}
            int amount=Integer.parseInt(value(price)),count=Integer.parseInt(value(rooms));double meters=Double.parseDouble(value(area).replace(',','.'));
            if(amount<1||amount>100000000||count<0||count>10||meters<1||meters>10000)throw new Exception();
            JSONObject data=Api.json("title",value(title),"city",value(place),"address",value(address),"price",amount,"rooms",count,"area",meters,"description",value(description),"photo",editorPhoto);
            data.put("property_type",KINDS[editorKind.getSelectedItemPosition()+1]);data.put("rent_period",PERIODS[editorPeriod.getSelectedItemPosition()+1]);
            save.setEnabled(false);error.setText("");hideKeyboard();
            int listingId=edit?currentListing.optInt("id"):0;
            call(()->api.request(edit?"PATCH":"POST",edit?"/listings/"+listingId:"/listings",data),r->{currentListing=r.optJSONObject("listing");editorDraft=null;toast("Объявление сохранено");show("detail",false);},e->{save.setEnabled(true);error.setText(e);});
        }catch(Exception e){error.setText("Проверьте стоимость, число комнат и площадь.");}});
    }
    @Override protected void onActivityResult(int requestCode,int resultCode,Intent data){super.onActivityResult(requestCode,resultCode,data);
        if(requestCode==701)editorDraft=null;
        if(requestCode==701&&resultCode==RESULT_OK&&data!=null&&data.getData()!=null){Uri uri=data.getData();
            call(()->{BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;try(InputStream in=getContentResolver().openInputStream(uri)){BitmapFactory.decodeStream(in,null,bounds);}
                if(bounds.outWidth<=0||bounds.outHeight<=0)throw new Exception("Не удалось прочитать изображение");BitmapFactory.Options options=new BitmapFactory.Options();int sample=1;while(bounds.outWidth/sample>1400||bounds.outHeight/sample>1400)sample*=2;options.inSampleSize=sample;
                Bitmap bitmap;try(InputStream in=getContentResolver().openInputStream(uri)){bitmap=BitmapFactory.decodeStream(in,null,options);}if(bitmap==null)throw new Exception("Изображение недоступно");
                ByteArrayOutputStream out=new ByteArrayOutputStream();bitmap.compress(Bitmap.CompressFormat.JPEG,78,out);bitmap.recycle();if(out.size()>1000000)throw new Exception("Выберите фотографию меньшего размера");
                return Api.json("photo",Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP));
            },r->{editorPhoto=r.optString("photo");photoButton.setText("✓ Фотография добавлена · заменить");},this::toast);
        }
    }
}
