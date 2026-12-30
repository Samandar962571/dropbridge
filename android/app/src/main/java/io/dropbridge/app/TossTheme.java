package io.dropbridge.app;

/** Appearance-only tokens shared with the approved Toss web palette. No UI or room state. */
final class TossTheme {
    static final String[] IDS={"light","dark","indigo","mint","sunset","mono"};
    static final String[] NAMES={"Toss","Dark","Indigo","Mint","Sunset","Mono"};
    private static final int[][] TOKENS={
        {0xfffff7d6,0xff111111,0xffffffff,0xff7cd4ff,0xffff9bbb,0xffb8f27c,0xffffd43b},
        {0xff191622,0xfffff7d6,0xff2a2538,0xff7cd4ff,0xffff9bbb,0xffb8f27c,0xffffd43b},
        {0xffe8eaff,0xff151b4d,0xffffffff,0xffaab4ff,0xffc9b6ff,0xffa5e8e0,0xffffe08a},
        {0xffe6faf0,0xff111111,0xffffffff,0xff9be7d8,0xffffc2b4,0xffc6f28f,0xfffff08a},
        {0xffffe9dc,0xff111111,0xffffffff,0xffffb37a,0xffff8fa3,0xffffd97a,0xffd9b8ff},
        {0xfff4f4f4,0xff111111,0xffffffff,0xffdddddd,0xffbbbbbb,0xffe9e9e9,0xffffffff}
    };
    static int index(String saved,boolean legacyDark) {
        for(int i=0;i<IDS.length;i++)if(IDS[i].equals(saved))return i;
        return legacyDark?1:0;
    }
    final String id;
    final boolean dark;
    final int background,text,paper,a,b,c,d,ink=0xff111111,outline=0xff111111;
    final int muted,soft,shadow,edge,accent,success,danger,nav;
    private TossTheme(int index){
        id=IDS[index];dark=index==1;int[] t=TOKENS[index];
        background=t[0];text=t[1];paper=t[2];a=t[3];b=t[4];c=t[5];d=t[6];
        muted=dark?0xffddd5e7:index==2?0xff383c65:0xff414141;
        soft=dark?0xff373044:index==2?0xfff1f2ff:index==3?0xfff4fff8:index==4?0xfffff5ef:index==5?0xffeeeeee:0xfffffbea;
        shadow=dark?0xff08070b:outline;edge=dark?0xff9a8caa:outline;
        accent=dark?0xfff1e0ff:index==2?0xff343d86:index==3?0xff185c4c:index==4?0xff813747:0xff272727;
        success=dark?0xffacfac8:0xff14532d;danger=dark?0xffffb1ba:0xff851e29;nav=dark?0xff111111:outline;
    }
    static TossTheme of(String saved,boolean legacyDark){return new TossTheme(index(saved,legacyDark));}
}
