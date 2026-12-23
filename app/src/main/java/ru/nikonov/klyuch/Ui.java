package ru.nikonov.klyuch;

import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import android.util.Base64;
import org.json.JSONObject;

final class Ui {
    static final int INK=Color.rgb(24,43,48), MUTED=Color.rgb(105,120,125), TEAL=Color.rgb(19,105,96),
            BG=Color.rgb(245,247,248), LINE=Color.rgb(225,232,233), SOFT=Color.rgb(230,241,237), WHITE=Color.WHITE;
    final Context c;
    Ui(Context context) { c=context; }
    int dp(float value) { return Math.round(value*c.getResources().getDisplayMetrics().density); }
    GradientDrawable shape(int color, int radius) {
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;
    }
    LinearLayout column() { LinearLayout v=new LinearLayout(c);v.setOrientation(LinearLayout.VERTICAL);return v; }
    LinearLayout row() { LinearLayout v=new LinearLayout(c);v.setOrientation(LinearLayout.HORIZONTAL);v.setGravity(Gravity.CENTER_VERTICAL);return v; }
    TextView text(String value, int sp, int color, boolean bold) {
        TextView v=new TextView(c);v.setText(value);v.setTextSize(sp);v.setTextColor(color);
        v.setFontFeatureSettings("kern");v.setLineSpacing(dp(2),1f);
        v.setTypeface(Typeface.create(bold?"sans-serif-medium":"sans-serif",bold?Typeface.BOLD:Typeface.NORMAL));return v;
    }
    TextView label(String value) { return text(value,13,MUTED,false); }
    void gap(LinearLayout layout,int height) { View v=new View(c);layout.addView(v,new LinearLayout.LayoutParams(1,dp(height))); }
    void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=dp(top);parent.addView(child,p);
    }
    LinearLayout card() { LinearLayout v=column();v.setPadding(dp(18),dp(18),dp(18),dp(18));v.setBackground(shape(WHITE,20));return v; }
    TextView button(String title,boolean primary,Runnable action) {
        TextView v=text(title,15,primary?WHITE:TEAL,true);v.setGravity(Gravity.CENTER);
        v.setMinHeight(dp(50));v.setPadding(dp(16),dp(12),dp(16),dp(12));v.setBackground(shape(primary?TEAL:SOFT,14));
        v.setClickable(true);v.setFocusable(true);v.setOnClickListener(w->action.run());return v;
    }
    EditText input(String hint,int type) {
        EditText v=new EditText(c);v.setTextColor(INK);v.setHintTextColor(MUTED);v.setTextSize(15);
        v.setPadding(dp(16),dp(13),dp(16),dp(13));v.setMinHeight(dp(52));v.setBackground(shape(WHITE,14));
        v.setSingleLine(true);v.setInputType(type);v.setHint(hint);return v;
    }
    EditText field(LinearLayout parent,String name,String value,int type) {
        add(parent,label(name),16);EditText v=input(name,type);v.setText(value);add(parent,v,7);return v;
    }
    TextView pill(String title,boolean active) {
        TextView v=text(title,12,active?TEAL:MUTED,true);v.setPadding(dp(11),dp(6),dp(11),dp(6));v.setBackground(shape(active?SOFT:BG,9));return v;
    }
    static String money(int amount) { return String.format(new java.util.Locale("ru","RU"),"%,d ₽",amount).replace(',',' '); }
    static String period(JSONObject o) { return "day".equals(o.optString("rent_period"))?"сутки":"месяц"; }
    static String rooms(JSONObject o) { int r=o.optInt("rooms");String kind=o.optString("property_type","apartment");return (kind.equals("house")?"Дом / коттедж":kind.equals("room")?"Комната":r==0?"Студия":r+"-комн. квартира")+" · "+o.optString("area")+" м²"; }
    View image(JSONObject listing,int height) {
        String photo=listing.optString("photo");View v;
        if (listing.optBoolean("external")) {
            TextView label=text("Фотографии на "+listing.optString("source_name"),14,MUTED,false);label.setGravity(Gravity.CENTER);label.setBackgroundColor(SOFT);v=label;height=80;
        } else if (!photo.isEmpty()) {
            try {
                byte[] data=Base64.decode(photo,Base64.DEFAULT);
                BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;BitmapFactory.decodeByteArray(data,0,data.length,bounds);
                BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=1;
                int width=c.getResources().getDisplayMetrics().widthPixels;
                while(bounds.outWidth/options.inSampleSize>width||bounds.outHeight/options.inSampleSize>dp(height)*2)options.inSampleSize*=2;
                Bitmap bitmap=BitmapFactory.decodeByteArray(data,0,data.length,options);
                if(bitmap==null)throw new IllegalArgumentException();
                ImageView im=new ImageView(c);im.setImageBitmap(bitmap);im.setScaleType(ImageView.ScaleType.CENTER_CROP);v=im;
            } catch(Exception e) {v=new RoomArt(c,listing.optInt("image_key"));}
        } else v=new RoomArt(c,listing.optInt("image_key"));
        v.setLayoutParams(new LinearLayout.LayoutParams(-1,dp(height)));v.setContentDescription("Изображение объекта");return v;
    }
    static final class RoomArt extends View {
        final Paint p=new Paint(3); final int variant;
        final Path light=new Path(),pot=new Path();
        static final int[] WALLS={0xffe6e4da,0xffdce7e5,0xffe8ddcf,0xffdbe0e6,0xffe0e5d7,0xffe3dce6};
        final Typeface face=Typeface.create("sans-serif",Typeface.NORMAL);
        public RoomArt(Context c){this(c,0);}
        RoomArt(Context c,int variant) {super(c);this.variant=variant;setContentDescription("Иллюстрация демонстрационного объекта");
            light.moveTo(50,220);light.lineTo(220,220);light.lineTo(365,360);light.lineTo(75,360);light.close();
            pot.moveTo(548,255);pot.lineTo(590,255);pot.lineTo(584,290);pot.lineTo(554,290);pot.close();
        }
        void rect(Canvas c,float l,float t,float r,float b,int color) {p.setColor(color);c.drawRect(l,t,r,b,p);}
        void round(Canvas c,float l,float t,float r,float b,float rad,int color) {p.setColor(color);c.drawRoundRect(l,t,r,b,rad,rad,p);}
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);canvas.save();canvas.scale(getWidth()/600f,getHeight()/360f);
            rect(canvas,0,0,600,360,WALLS[Math.floorMod(variant,WALLS.length)]);
            rect(canvas,0,265,600,360,0xffb6a48c);rect(canvas,0,260,600,267,0xffeeeae1);
            rect(canvas,28,30,224,230,0xfff8f6ef);rect(canvas,38,40,214,220,0xffb9d5d9);
            rect(canvas,43,118,210,124,0xfffcfbf7);rect(canvas,120,42,128,220,0xfffcfbf7);
            p.setColor(0x33fff8db);canvas.drawPath(light,p);
            rect(canvas,242,42,327,133,0xfff7f5ef);rect(canvas,250,50,319,125,0xffb4c3b4);
            p.setColor(0xffe5c792);canvas.drawCircle(288,80,20,p);rect(canvas,250,108,319,125,0xff6a8878);
            int sofa=variant%2==0?0xff6d8b7e:0xff9a887c;
            round(canvas,233,196,541,286,13,sofa);round(canvas,216,225,554,290,13,sofa);
            round(canvas,246,211,372,257,8,variant%2==0?0xff93ad9b:0xffb8a797);
            round(canvas,382,211,518,257,8,variant%2==0?0xff93ad9b:0xffb8a797);
            round(canvas,255,214,293,248,4,0xffddd8bf);round(canvas,470,214,510,248,4,0xffeee8d7);
            rect(canvas,237,286,246,305,0xff66584b);rect(canvas,520,286,529,305,0xff66584b);
            p.setColor(0xffdbd7c8);canvas.drawOval(118,286,419,350,p);
            p.setColor(0xffb2906c);canvas.drawOval(226,281,360,312,p);rect(canvas,251,307,258,330,0xff856e56);rect(canvas,331,307,338,330,0xff856e56);
            rect(canvas,566,160,572,269,0xff766952);p.setColor(0xff53765c);canvas.drawOval(543,129,573,206,p);canvas.drawOval(565,108,589,177,p);
            p.setColor(0xffcfb293);canvas.drawPath(pot,p);
            rect(canvas,13,14,237,39,0x990c3433);p.setColor(Color.WHITE);p.setTypeface(face);p.setTextSize(16);canvas.drawText("ДЕМО · ИЛЛЮСТРАЦИЯ",20,31,p);
            canvas.restore();
        }
    }
}
