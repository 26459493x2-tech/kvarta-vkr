package ru.nikonov.klyuch;
import android.app.*;
import android.content.*;
import android.graphics.Bitmap;
import android.os.Bundle;
import org.json.*;
import java.io.*;
/** Run only on a clean TEST installation. No remote service is used. */
public final class SmokeInstrumentation extends Instrumentation {
 int checks=0;
 void require(boolean b,String message){if(!b)throw new AssertionError(message);checks++;}
 interface Operation{void run()throws Exception;}
 void denied(int status,Operation action)throws Exception{try{action.run();throw new AssertionError("Expected "+status);}catch(Api.ApiException e){require(e.status==status,"Unexpected status "+e.status);}}
 @Override public void onCreate(Bundle args){super.onCreate(args);start();}
 @Override public void onStart(){Bundle result=new Bundle();try{
  Api api=new Api(getTargetContext());api.setBaseUrl("local://device");require(api.isLocal(),"Local mode");
  require(api.request("GET","/health",null).getBoolean("ok"),"Health");
  require(api.request("GET","/catalog-info",null).getInt("external_listings")==2759,"External snapshot");
  JSONObject catalog=api.request("GET","/listings",null);require(catalog.getInt("total")==2760,"Clean database required");require(catalog.getJSONArray("items").length()==12,"Page size");
  JSONObject demo=null,external=null;JSONArray rows=catalog.getJSONArray("items");for(int i=0;i<rows.length();i++){JSONObject row=rows.getJSONObject(i);if(row.optBoolean("is_demo"))demo=row;if(row.optBoolean("external"))external=row;}
  require(demo!=null&&external!=null,"Demo and external cards");final int did=demo.getInt("id"),eid=external.getInt("id");
  api.saveSession(api.request("POST","/auth/login",Api.json("email","tenant@demo.local","password","Demo2026!")));
  require(api.request("POST","/favorites/"+did,Api.json()).getBoolean("favorite"),"Favorite add");require(!api.request("POST","/favorites/"+did,Api.json()).getBoolean("favorite"),"Favorite remove");
  denied(409,()->api.request("POST","/requests",Api.json("listing_id",eid,"note","Test external request")));
  int rid=api.request("POST","/requests",Api.json("listing_id",did,"note","Test local request")).getJSONObject("request").getInt("id");
  denied(409,()->api.request("POST","/requests",Api.json("listing_id",did,"note","Duplicate active request")));
  JSONObject message=Api.json("body","Test idempotent message","client_id","native-test-message-001");api.request("POST","/requests/"+rid+"/messages",message);api.request("POST","/requests/"+rid+"/messages",message);
  require(api.request("GET","/requests/"+rid+"/messages",null).getJSONArray("items").length()==2,"No duplicate message");
  denied(409,()->api.request("PATCH","/requests/"+rid,Api.json("status","accepted")));
  api.clearSession();api.saveSession(api.request("POST","/auth/login",Api.json("email","owner@demo.local","password","Demo2026!")));
  require(api.request("PATCH","/requests/"+rid,Api.json("status","accepted")).getJSONObject("request").getString("status").equals("accepted"),"Owner accepts");
  api.request("PATCH","/requests/"+rid,Api.json("status","completed"));
  denied(409,()->api.request("POST","/requests/"+rid+"/messages",Api.json("body","Closed message","client_id","closed-message-test")));
  require(api.request("GET","/requests/"+rid+"/messages",null).getJSONArray("items").length()==2,"History available");api.clearSession();
  Intent intent=new Intent(getTargetContext(),MainActivity.class);intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);startActivitySync(intent);waitForIdleSync();Thread.sleep(3000);
  Bitmap shot=getUiAutomation().takeScreenshot();require(shot!=null,"UI screenshot");try(FileOutputStream f=new FileOutputStream(new File(getTargetContext().getExternalFilesDir(null),"offline-catalog.png"))){shot.compress(Bitmap.CompressFormat.PNG,100,f);}shot.recycle();
  result.putString("stream","PASS: "+checks+" autonomous contract checks and catalog launch. Manual UI scenarios remain.\n");finish(Activity.RESULT_OK,result);
 }catch(Throwable error){result.putString("stream","FAIL after "+checks+" checks: "+error+"\n");finish(Activity.RESULT_CANCELED,result);}}
}
