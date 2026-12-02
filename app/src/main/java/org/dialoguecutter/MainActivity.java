package org.dialoguecutter;
import android.app.*; import android.os.*; import android.content.*; import android.net.Uri; import android.widget.*; import android.provider.*; import android.media.MediaMetadataRetriever; import java.io.*; import java.util.*; import java.util.regex.*; import java.nio.charset.StandardCharsets;
import androidx.media3.common.*; import androidx.media3.effect.Presentation; import androidx.media3.transformer.*;
@androidx.media3.common.util.UnstableApi
public class MainActivity extends Activity {
 Uri movie,folder; ArrayList<Uri> subs=new ArrayList<>(); TextView status; EditText gap,pad,height; Button start; Transformer transformer; File temp; Handler handler=new Handler();
 static class Cue {long a,b; String text; Cue(long a,long b,String t){this.a=a;this.b=b;this.text=t;}}
 public void onCreate(Bundle b){super.onCreate(b); LinearLayout l=new LinearLayout(this);l.setOrientation(1);l.setPadding(32,32,32,32); ScrollView sc=new ScrollView(this);sc.addView(l);setContentView(sc); TextView title=new TextView(this);title.setText("Dialogue Cutter");title.setTextSize(28);l.addView(title);button(l,"Select movie",()->pick(1,"video/*",false));button(l,"Select subtitle tracks",()->pick(2,"*/*",true));button(l,"Select output folder",()->startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),3));gap=field(l,"Minimum gap (seconds)","10");pad=field(l,"Padding each side (seconds)","2");height=field(l,"Output height (pixels)","720");start=button(l,"Cut and export",()->run());status=new TextView(this);l.addView(status);}
 Button button(LinearLayout l,String s,Runnable r){Button b=new Button(this);b.setText(s);l.addView(b);b.setOnClickListener(v->{if(start==null||start.isEnabled())r.run();});return b;}
 EditText field(LinearLayout l,String s,String d){TextView t=new TextView(this);t.setText(s);l.addView(t);EditText e=new EditText(this);e.setInputType(2);e.setText(d);l.addView(e);return e;}
 void pick(int n,String type,boolean multi){Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT);i.setType(type);i.addCategory(Intent.CATEGORY_OPENABLE);i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,multi);startActivityForResult(i,n);}
 protected void onActivityResult(int n,int r,Intent i){super.onActivityResult(n,r,i);if(r!=RESULT_OK||i==null)return;if(n==1){movie=i.getData();detectMovieHeight();}if(n==2){subs.clear();if(i.getClipData()!=null)for(int j=0;j<i.getClipData().getItemCount();j++)subs.add(i.getClipData().getItemAt(j).getUri());else if(i.getData()!=null)subs.add(i.getData());}if(n==3)folder=i.getData();status.setText("Movie: "+(movie!=null)+" | Tracks: "+subs.size()+" | Folder: "+(folder!=null));}
 void detectMovieHeight(){if(movie==null)return;MediaMetadataRetriever mm=new MediaMetadataRetriever();try{mm.setDataSource(this,movie);String h=mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);String rotation=mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);if("90".equals(rotation)||"270".equals(rotation))h=mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);if(h!=null&&Integer.parseInt(h)>0)height.setText(h);}catch(Exception e){android.util.Log.w("DialogueCutter","Could not detect movie height",e);Toast.makeText(this,"Could not detect resolution; enter output height manually",Toast.LENGTH_LONG).show();}finally{try{mm.release();}catch(Exception ignored){}}}
 long ms(String s){String[] p=s.split("[:,.]");return Long.parseLong(p[0])*3600000+Long.parseLong(p[1])*60000+Long.parseLong(p[2])*1000+Long.parseLong(p[3]);}
 String stamp(long n){return String.format(Locale.US,"%02d:%02d:%02d,%03d",n/3600000,n/60000%60,n/1000%60,n%1000);}
 ArrayList<Cue> read(Uri u)throws Exception{String s;try(InputStream in=getContentResolver().openInputStream(u)){ByteArrayOutputStream o=new ByteArrayOutputStream();byte[] buf=new byte[8192];int n;while((n=in.read(buf))!=-1)o.write(buf,0,n);s=new String(o.toByteArray(),StandardCharsets.UTF_8).replace("\r","").replace("\uFEFF","");}ArrayList<Cue> out=new ArrayList<>();Pattern p=Pattern.compile("(\\d+:\\d+:\\d+[,\\.]\\d{3})\\s*-->\\s*(\\d+:\\d+:\\d+[,\\.]\\d{3})[^\\n]*\\n(.*)",Pattern.DOTALL);for(String block:s.trim().split("\\n[ \\t]*\\n")){Matcher m=p.matcher(block);if(m.find())out.add(new Cue(ms(m.group(1)),ms(m.group(2)),m.group(3)));}if(out.isEmpty())throw new IOException("No subtitle cues found");return out;}
 void run(){try{if(movie==null||folder==null||subs.isEmpty())throw new IOException("Select movie, subtitles and output folder");long g=1000L*Integer.parseInt(gap.getText().toString()),p=1000L*Integer.parseInt(pad.getText().toString());int h=Integer.parseInt(height.getText().toString());if(g<=2*p||h<144)throw new IOException("Gap must exceed twice padding; height must be at least 144");MediaMetadataRetriever mm=new MediaMetadataRetriever();mm.setDataSource(this,movie);long duration=Long.parseLong(mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));mm.release();ArrayList<ArrayList<Cue>> tracks=new ArrayList<>();ArrayList<Cue> all=new ArrayList<>();for(Uri u:subs){ArrayList<Cue> t=read(u);tracks.add(t);all.addAll(t);}all.sort(Comparator.comparingLong(c->c.a));ArrayList<long[]> spans=new ArrayList<>();for(Cue c:all){if(c.b>duration||c.a<0||c.b<=c.a)throw new IOException("Invalid cue or subtitle exceeds movie duration");if(spans.isEmpty()||c.a-spans.get(spans.size()-1)[1]>=g)spans.add(new long[]{c.a,c.b});else {long[] last=spans.get(spans.size()-1);last[1]=Math.max(last[1],c.b);}}for(int j=0;j<spans.size();j++){long[] s=spans.get(j);s[0]=j==0&&s[0]<g?0:Math.max(0,s[0]-p);s[1]=j==spans.size()-1&&duration-s[1]<g?duration:Math.min(duration,s[1]+p);}
 // Only the first span may preserve the opening gap.
 for(int j=1;j<spans.size();j++){long[] s=spans.get(j);if(s[0]==0)throw new IOException("Overlapping cuts");}
 beginBatches(tracks,spans,h,duration);
 }catch(Exception e){fail(e);}}

 static class Batch { ArrayList<long[]> spans; File file; int attempts; Batch(ArrayList<long[]> s,File f){spans=s;file=f;} }
 ArrayList<Batch> queue=new ArrayList<>(); ArrayList<File> completed=new ArrayList<>();
 ArrayList<ArrayList<Cue>> jobTracks; ArrayList<long[]> jobSpans; int jobHeight; Uri jobMovie; File jobDir; long planned,done; boolean joining;
 long spanLength(ArrayList<long[]> ss){long n=0;for(long[] x:ss)n+=x[1]-x[0];return n;}
 void beginBatches(ArrayList<ArrayList<Cue>> tracks,ArrayList<long[]> spans,int h,long duration)throws Exception{
  jobTracks=tracks;jobSpans=spans;jobHeight=h;jobMovie=movie;planned=spanLength(spans);done=0;joining=false;queue.clear();completed.clear();
  File root=getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES);if(root==null)root=getFilesDir();
  StringBuilder key=new StringBuilder("batch-v1|").append(movie).append('|').append(duration).append('|').append(h);
  try(android.database.Cursor c=getContentResolver().query(movie,null,null,null,null)){if(c!=null&&c.moveToFirst()){int i=c.getColumnIndex(OpenableColumns.SIZE);if(i>=0)key.append('|').append(c.getLong(i));}}
  for(long[] x:spans)key.append('|').append(x[0]).append(':').append(x[1]);
  byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(key.toString().getBytes(StandardCharsets.UTF_8));StringBuilder hex=new StringBuilder();for(byte v:digest)hex.append(String.format(Locale.US,"%02x",v&255));
  jobDir=new File(root,"chunks-"+hex);if(!jobDir.isDirectory()&&!jobDir.mkdirs())throw new IOException("Cannot create chunk workspace");
  ArrayList<long[]> group=new ArrayList<>();long len=0;int index=0;
  for(long[] x:spans){long at=x[0];while(at<x[1]){long end=Math.min(x[1],at+300000-len);group.add(new long[]{at,end});len+=end-at;at=end;if(len>=300000){queue.add(new Batch(group,new File(jobDir,"part-"+(index++)+".mp4")));group=new ArrayList<>();len=0;}}}
  if(!group.isEmpty())queue.add(new Batch(group,new File(jobDir,"part-"+index+".mp4")));
  start.setEnabled(false);nextBatch();
 }
 File marker(File f){return new File(f.getPath()+".ok");}
 boolean ready(File f){return f.isFile()&&f.length()>0&&marker(f).isFile();}
 void nextBatch(){try{
  while(!queue.isEmpty()&&ready(queue.get(0).file)){Batch b=queue.remove(0);completed.add(b.file);done+=spanLength(b.spans);}
  if(queue.isEmpty()){joinBatches();return;}
  Batch b=queue.get(0);
  // Restore a previously split batch rather than re-encoding its successful children.
  File split=new File(b.file.getPath()+".split");if(split.exists()&&splitBatch(b)){nextBatch();return;}
  temp=b.file;if(temp.exists()&&!temp.delete())throw new IOException("Cannot replace "+temp);
  ArrayList<EditedMediaItem> items=new ArrayList<>();
  for(long[] x:b.spans){MediaItem m=new MediaItem.Builder().setUri(jobMovie).setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder().setStartPositionMs(x[0]).setEndPositionMs(x[1]).build()).build();items.add(new EditedMediaItem.Builder(m).setEffects(new Effects(Collections.emptyList(),Collections.singletonList(Presentation.createForHeight(jobHeight)))).build());}
  Composition c=new Composition.Builder(new EditedMediaItemSequence(items)).build();
  transformer=new Transformer.Builder(this).setMaxDelayBetweenMuxerSamplesMs(120000L).setVideoMimeType(MimeTypes.VIDEO_H264).setAudioMimeType(MimeTypes.AUDIO_AAC).addListener(new Transformer.Listener(){
   public void onCompleted(Composition c,ExportResult r){handler.removeCallbacksAndMessages(null);try{if(!b.file.isFile()||b.file.length()==0)throw new IOException("Empty chunk");if(!marker(b.file).createNewFile()&&!marker(b.file).exists())throw new IOException("Cannot checkpoint chunk");handler.post(()->nextBatch());}catch(Exception e){fail(e);}}
   public void onError(Composition c,ExportResult r,ExportException e){handler.removeCallbacksAndMessages(null);try{if(b.attempts++==0){status.setText("Retrying failed chunk");handler.post(()->nextBatch());}else if(splitBatch(b)){handler.post(()->nextBatch());}else fail(new IOException("Failed source interval "+stamp(b.spans.get(0)[0])+" to "+stamp(b.spans.get(b.spans.size()-1)[1]),e));}catch(Exception ex){fail(ex);}}
  }).build();transformer.start(c,temp.getAbsolutePath());poll(b);
 }catch(Exception e){fail(e);}}
 boolean splitBatch(Batch b)throws IOException{
  long length=spanLength(b.spans);if(length<=15000)return false;
  ArrayList<long[]> left=new ArrayList<>(),right=new ArrayList<>();long remaining=length/2;
  for(long[] x:b.spans){long n=x[1]-x[0];if(remaining<=0)right.add(x);else if(remaining>=n){left.add(x);remaining-=n;}else{left.add(new long[]{x[0],x[0]+remaining});right.add(new long[]{x[0]+remaining,x[1]});remaining=0;}}
  if(left.isEmpty()||right.isEmpty())return false;
  File flag=new File(b.file.getPath()+".split");if(!flag.exists()&&!flag.createNewFile())throw new IOException("Cannot checkpoint split");
  b.file.delete();queue.remove(0);queue.add(0,new Batch(right,new File(b.file.getPath()+".b.mp4")));queue.add(0,new Batch(left,new File(b.file.getPath()+".a.mp4")));return true;
 }
 void poll(Batch b){handler.postDelayed(new Runnable(){public void run(){if(start.isEnabled())return;ProgressHolder ph=new ProgressHolder();int p=transformer.getProgress(ph)==Transformer.PROGRESS_STATE_AVAILABLE?ph.progress:0;if(joining)status.setText("Joining completed chunks: "+p+"%");else status.setText("Encoding: "+Math.min(99,(done+spanLength(b.spans)*p/100)*100/planned)+"% | completed chunks: "+completed.size()+" | source "+stamp(b.spans.get(0)[0]));handler.postDelayed(this,1000);}},1000);}
 void joinBatches()throws Exception{
  joining=true;temp=new File(jobDir,"joined.mp4");if(temp.exists()&&!temp.delete())throw new IOException("Cannot replace joined file");
  ArrayList<EditedMediaItem> items=new ArrayList<>();for(File f:completed)items.add(new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(f))).build());
  Composition c=new Composition.Builder(new EditedMediaItemSequence(items)).setTransmuxAudio(true).setTransmuxVideo(true).build();
  transformer=new Transformer.Builder(this).setMaxDelayBetweenMuxerSamplesMs(120000L).addListener(new Transformer.Listener(){
   public void onCompleted(Composition c,ExportResult r){handler.removeCallbacksAndMessages(null);status.setText("Saving joined movie and subtitles");new Thread(()->{try{save(jobTracks,jobSpans);File[] files=jobDir.listFiles();if(files!=null)for(File f:files)f.delete();jobDir.delete();runOnUiThread(()->{status.setText("Export complete");start.setEnabled(true);});}catch(Exception e){runOnUiThread(()->fail(e));}}).start();}
   public void onError(Composition c,ExportResult r,ExportException e){fail(new IOException("Joining chunks failed; completed chunks retained",e));}
  }).build();transformer.start(c,temp.getAbsolutePath());poll(null);
 }
 void fail(Exception e){handler.removeCallbacksAndMessages(null);StringBuilder detail=new StringBuilder();Throwable t=e;for(int i=0;t!=null&&i<12;i++,t=t.getCause()){if(i>0)detail.append("\nCaused by: ");detail.append(t.toString());}if(e instanceof ExportException)detail.append("\nMedia3 error code: ").append(((ExportException)e).errorCode);if(temp!=null)detail.append("\nTemporary file: ").append(temp.length()/1048576).append(" MiB; free space: ").append(temp.getParentFile().getUsableSpace()/1048576).append(" MiB");android.util.Log.e("DialogueCutter","Export failed",e);status.setText(detail.toString());status.setTextIsSelectable(true);start.setEnabled(true);}
 Uri output(String name,String mime)throws Exception{return DocumentsContract.createDocument(getContentResolver(),DocumentsContract.buildDocumentUriUsingTree(folder,DocumentsContract.getTreeDocumentId(folder)),mime,name);}
 void save(ArrayList<ArrayList<Cue>> tracks,ArrayList<long[]> spans)throws Exception{if(!temp.isFile()||temp.length()==0)throw new IOException("Export file missing or empty: "+temp);Uri videoTarget=output("Dialogue-cut.mp4","video/mp4");try(InputStream in=new FileInputStream(temp);OutputStream out=getContentResolver().openOutputStream(videoTarget,"w")){if(out==null)throw new IOException("Selected folder refused to create the output video");byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}for(int j=0;j<tracks.size();j++){StringBuilder b=new StringBuilder();int k=1;for(Cue c:tracks.get(j)){long offset=0;for(long[] s:spans){if(c.a>=s[0]&&c.b<=s[1]){b.append(k++).append('\n').append(stamp(offset+c.a-s[0])).append(" --> ").append(stamp(offset+c.b-s[0])).append('\n').append(c.text).append("\n\n");break;}offset+=s[1]-s[0];}}try(OutputStream out=getContentResolver().openOutputStream(output("Dialogue-track-"+(j+1)+".srt","application/x-subrip"))){out.write(b.toString().getBytes(StandardCharsets.UTF_8));}}if(!temp.delete())android.util.Log.w("DialogueCutter","Unable to remove temporary export: "+temp);}
}
