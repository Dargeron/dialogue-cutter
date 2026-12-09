package org.dialoguecutter;
import android.media.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;

final class MultiTrackMuxer {
 static class Track {
  MediaExtractor extractor; int output; long last=-1;
  Track(File file,String type,MediaMuxer muxer,String language)throws IOException{
   extractor=new MediaExtractor();
   try{
    extractor.setDataSource(file.getAbsolutePath());int index=-1;
    for(int i=0;i<extractor.getTrackCount();i++){MediaFormat f=extractor.getTrackFormat(i);if(f.getString(MediaFormat.KEY_MIME).startsWith(type)){index=i;if(language!=null)f.setString(MediaFormat.KEY_LANGUAGE,language);output=muxer.addTrack(f);break;}}
    if(index<0)throw new IOException("Missing "+type+" in "+file);extractor.selectTrack(index);
   }catch(Exception e){extractor.release();throw new IOException("Cannot open "+file,e);}
  }
 }
 static void combine(File video,List<File> audio,List<String> languages,File target)throws IOException{
  MediaMuxer muxer=new MediaMuxer(target.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
  List<Track> tracks=new ArrayList<>();boolean started=false,success=false;
  try{
   tracks.add(new Track(video,"video/",muxer,null));
   for(int i=0;i<audio.size();i++)tracks.add(new Track(audio.get(i),"audio/",muxer,languages.get(i)));
   muxer.start();started=true;
   ByteBuffer buffer=ByteBuffer.allocateDirect(1024*1024);MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
   while(true){
    Track next=null;long time=Long.MAX_VALUE;
    for(Track t:tracks){long p=t.extractor.getSampleTime();if(p>=0&&p<time){next=t;time=p;}}
    if(next==null)break;
    // Encoded video frames may have reordered PTS; keep original order within each track.
    buffer.clear();long sampleSize=next.extractor.getSampleSize();
    if(sampleSize>Integer.MAX_VALUE)throw new IOException("Oversized encoded sample");
    if(sampleSize>buffer.capacity())buffer=ByteBuffer.allocateDirect((int)sampleSize);
    int size=next.extractor.readSampleData(buffer,0);if(size<0)throw new IOException("Unexpected end of track");
    info.set(0,size,time,(next.extractor.getSampleFlags()&MediaExtractor.SAMPLE_FLAG_SYNC)!=0?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
    muxer.writeSampleData(next.output,buffer,info);next.extractor.advance();
   }
   muxer.stop();started=false;success=true;
  }finally{for(Track t:tracks)t.extractor.release();if(started)try{muxer.stop();}catch(Exception ignored){}try{muxer.release();}finally{if(!success)target.delete();}}
 }
}
