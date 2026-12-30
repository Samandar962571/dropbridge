package io.dropbridge.app;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.zip.Deflater;

/** Local archive creation; never holds a received file in memory. */
final class ReceivedZip {
    interface Source { InputStream open() throws Exception; }
    interface Progress { void update(int complete, int total); }
    static final class Item {
        final String name; final long size; final Source source;
        Item(String name,long size,Source source){this.name=name;this.size=size;this.source=source;}
    }
    static String uniqueName(String name,Set<String> used){
        String base=(name==null?"":name).replaceAll("[\\\\/:*?\\x22<>|\\p{Cntrl}]","_").replaceAll("^[. ]+|[. ]+$","");
        if(base.isEmpty())base="file";
        if(base.matches("(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?$"))base="_"+base;
        if(base.codePointCount(0,base.length())>160)base=base.substring(0,base.offsetByCodePoints(0,160));
        int dot=base.lastIndexOf('.');String stem=dot>0?base.substring(0,dot):base,ext=dot>0?base.substring(dot):"";
        String result=base;int i=2;
        while(!used.add(result.toLowerCase(Locale.ROOT)))result=stem+" ("+(i++)+")"+ext;
        return result;
    }
    static void write(OutputStream output,List<Item> files,Progress progress)throws Exception{
        if(files.isEmpty())throw new IOException("No received files");
        Set<String> used=new HashSet<>();byte[] buffer=new byte[65536];int complete=0;
        try(ZipOutputStream zip=new ZipOutputStream(output)){
            zip.setLevel(Deflater.NO_COMPRESSION);
            for(Item item:files){
                try(InputStream input=item.source.open()){
                    if(input==null)throw new IOException("Received file unavailable");
                    ZipEntry entry=new ZipEntry(uniqueName(item.name,used));zip.putNextEntry(entry);
                    long total=0;int count;while((count=input.read(buffer))!=-1){zip.write(buffer,0,count);total+=count;}
                    if(total!=item.size)throw new IOException("Received file changed");
                    zip.closeEntry();
                }
                progress.update(++complete,files.size());
            }
            zip.finish();
        }
    }
}
