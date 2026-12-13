package io.github.spingday97.xingzhizc;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES30;
import android.opengl.GLUtils;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * OpenGL ES 3.0 实时画面还原渲染器（1:1 移植自星织 2.1.1 WebGL 2 Shader，兼容旧版热更新）。
 */
public class XingzhiRenderer {
    private static final String TAG = "DouyuPlus_XingzhiGL";

    private static final String VERTEX_SHADER =
            "#version 300 es\n"
            + "void main(){\n"
            + "  vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);\n"
            + "  gl_Position=vec4(p*2.-1.,0.,1.);\n"
            + "}\n";

    private static final String FRAGMENT_COMMON =
            "#version 300 es\n"
            + "precision highp float;\n"
            + "precision highp int;\n"
            + "precision highp sampler2D;\n"
            + "uniform sampler2D frame, layoutMap, bits;\n"
            + "uniform vec2 size, origin;\n"
            + "uniform vec4 area;\n"
            + "uniform float split, preserve;\n"
            + "uniform vec3 adjust;\n"
            + "out vec4 pixel;\n"
            + "ivec4 cell(vec2 p){ return ivec4(texelFetch(layoutMap,ivec2(p),0)*255.+0.5); }\n"
            + "vec3 permute(vec3 c,int k){\n"
            + "  if(k>=6) c=1.-c;\n"
            + "  k=k%6;\n"
            + "  if(k==1) return c.gbr;\n"
            + "  if(k==2) return c.brg;\n"
            + "  if(k==3) return c.rbg;\n"
            + "  if(k==4) return c.grb;\n"
            + "  if(k==5) return c.bgr;\n"
            + "  return c;\n"
            + "}\n"
            + "vec3 sampleFrame(vec2 p){\n"
            + "  ivec2 dim=textureSize(frame,0);\n"
            + "  return texelFetch(frame,clamp(ivec2(floor(p)),ivec2(0),dim-1),0).rgb;\n"
            + "}\n";

    private static final String SAMPLE_PASS =
            "void main(){\n"
            + "  vec3 s=vec3(0.);\n"
            + "  for(int j=-1;j<=1;j++)\n"
            + "    for(int i=-1;i<=1;i++)\n"
            + "      s+=sampleFrame(area.xy+area.zw*(vec2(gl_FragCoord.x,0.5)+vec2(i,j)*0.19)/vec2(80.,45.));\n"
            + "  pixel=vec4(s/9.,1.);\n"
            + "}\n";

    private static final String DISPLAY_PASS =
            "const vec3 luma=vec3(0.2126,0.7152,0.0722);\n"
            + "float peak(vec3 v){return max(max(v.r,v.g),v.b);}\n"
            + "float contrast(vec3 a,vec3 b){\n"
            + "  vec3 diff=a-b;\n"
            + "  return max(abs(dot(diff,luma)),0.32*peak(abs(diff)));\n"
            + "}\n"
            + "vec3 sampleTileBilinear(vec2 p,vec2 lo,vec2 hi){\n"
            + "  vec2 c=clamp(p-0.5,lo,hi);\n"
            + "  vec2 f=floor(c);\n"
            + "  vec2 t=c-f;\n"
            + "  vec2 p0=clamp(f,lo,hi);\n"
            + "  vec2 p1=clamp(f+1.,lo,hi);\n"
            + "  vec3 a=sampleFrame(vec2(p0.x,p0.y));\n"
            + "  vec3 b=sampleFrame(vec2(p1.x,p0.y));\n"
            + "  vec3 d=sampleFrame(vec2(p0.x,p1.y));\n"
            + "  vec3 e=sampleFrame(vec2(p1.x,p1.y));\n"
            + "  return mix(mix(a,b,t.x),mix(d,e,t.x),t.y);\n"
            + "}\n"
            + "vec4 catmullW(float t){\n"
            + "  float t2=t*t; float t3=t2*t;\n"
            + "  return vec4(-0.5*t3+t2-0.5*t, 1.5*t3-2.5*t2+1., -1.5*t3+2.*t2+0.5*t, 0.5*t3-0.5*t2);\n"
            + "}\n"
            + "vec3 sampleTileBicubic(vec2 p,vec2 lo,vec2 hi){\n"
            + "  vec2 c=clamp(p-0.5,lo,hi);\n"
            + "  vec2 f=floor(c);\n"
            + "  vec2 t=c-f;\n"
            + "  if(max(t.x,t.y)<0.001){return sampleFrame(clamp(f,lo,hi));}\n"
            + "  vec4 wx=catmullW(t.x);\n"
            + "  vec4 wy=catmullW(t.y);\n"
            + "  float xs[4]; float ys[4];\n"
            + "  xs[0]=clamp(f.x-1.,lo.x,hi.x); xs[1]=clamp(f.x,lo.x,hi.x);\n"
            + "  xs[2]=clamp(f.x+1.,lo.x,hi.x); xs[3]=clamp(f.x+2.,lo.x,hi.x);\n"
            + "  ys[0]=clamp(f.y-1.,lo.y,hi.y); ys[1]=clamp(f.y,lo.y,hi.y);\n"
            + "  ys[2]=clamp(f.y+1.,lo.y,hi.y); ys[3]=clamp(f.y+2.,lo.y,hi.y);\n"
            + "  vec3 s11=sampleFrame(vec2(xs[1],ys[1]));\n"
            + "  vec3 s21=sampleFrame(vec2(xs[2],ys[1]));\n"
            + "  vec3 s12=sampleFrame(vec2(xs[1],ys[2]));\n"
            + "  vec3 s22=sampleFrame(vec2(xs[2],ys[2]));\n"
            + "  vec3 mn4=min(min(s11,s21),min(s12,s22));\n"
            + "  vec3 mx4=max(max(s11,s21),max(s12,s22));\n"
            + "  vec3 r0=sampleFrame(vec2(xs[0],ys[0]))*wx.x+sampleFrame(vec2(xs[1],ys[0]))*wx.y+sampleFrame(vec2(xs[2],ys[0]))*wx.z+sampleFrame(vec2(xs[3],ys[0]))*wx.w;\n"
            + "  vec3 r1=sampleFrame(vec2(xs[0],ys[1]))*wx.x+s11*wx.y+s21*wx.z+sampleFrame(vec2(xs[3],ys[1]))*wx.w;\n"
            + "  vec3 r2=sampleFrame(vec2(xs[0],ys[2]))*wx.x+s12*wx.y+s22*wx.z+sampleFrame(vec2(xs[3],ys[2]))*wx.w;\n"
            + "  vec3 r3=sampleFrame(vec2(xs[0],ys[3]))*wx.x+sampleFrame(vec2(xs[1],ys[3]))*wx.y+sampleFrame(vec2(xs[2],ys[3]))*wx.z+sampleFrame(vec2(xs[3],ys[3]))*wx.w;\n"
            + "  vec3 res=r0*wy.x+r1*wy.y+r2*wy.z+r3*wy.w;\n"
            + "  return clamp(res,mn4,mx4);\n"
            + "}\n"
            + "vec3 restoreTile(vec2 block,vec2 q,vec2 tile,float guard,bool filterEdge){\n"
            + "  ivec4 m=cell(block);\n"
            + "  if((m.b&4)!=0) q.y=1.-q.y;\n"
            + "  if((m.b&2)!=0) q.x=1.-q.x;\n"
            + "  if((m.b&1)!=0) q=q.yx;\n"
            + "  vec2 base=area.xy+vec2(0.,area.w/45.)+vec2(m.xy)*tile;\n"
            + "  vec2 at=base+clamp(q*tile,vec2(guard),tile-guard);\n"
            + "  int k=m.a%6;\n"
            + "  int inv=m.a+(k==1?1:(k==2?-1:0));\n"
            + "  bool exact1to1=abs(size.x-area.z)<64.&&abs(size.y-area.w)<64.;\n"
            + "  vec3 c;\n"
            + "  if(exact1to1||(!filterEdge&&guard>0.&&guard<1.2)){\n"
            + "    c=permute(sampleFrame(at),inv);\n"
            + "  }else{\n"
            + "    vec2 lo=ceil(base+vec2(guard));\n"
            + "    vec2 hi=max(lo,floor(base+tile-vec2(1.+guard)));\n"
            + "    c=permute(sampleTileBilinear(at,lo,hi),inv);\n"
            + "  }\n"
            + "  if(filterEdge&&adjust.z>0.){\n"
            + "    float deep=min(guard+1.6,0.4*min(tile.x,tile.y));\n"
            + "    vec2 innerAt=base+clamp(q*tile,vec2(deep),tile-deep);\n"
            + "    vec3 inner;\n"
            + "    if(exact1to1){\n"
            + "      inner=permute(sampleFrame(innerAt),inv);\n"
            + "    }else{\n"
            + "      vec2 dlo=ceil(base+vec2(deep));\n"
            + "      vec2 dhi=max(dlo,floor(base+tile-vec2(1.+deep)));\n"
            + "      inner=permute(sampleTileBilinear(innerAt,dlo,dhi),inv);\n"
            + "    }\n"
            + "    float flatRegion=1.-smoothstep(.018,.075,contrast(c,inner));\n"
            + "    float dark=1.-smoothstep(.12,.55,dot(c,luma));\n"
            + "    c=mix(c,inner,flatRegion*adjust.z*(.35+.4*dark));\n"
            + "  }\n"
            + "  return c;\n"
            + "}\n"
            + "vec3 sharpenTile(vec2 block,vec2 q,vec2 tile,vec3 c){\n"
            + "  ivec4 m=cell(block);\n"
            + "  if((m.b&4)!=0) q.y=1.-q.y;\n"
            + "  if((m.b&2)!=0) q.x=1.-q.x;\n"
            + "  if((m.b&1)!=0) q=q.yx;\n"
            + "  vec2 at=area.xy+vec2(0.,area.w/45.)+(vec2(m.xy)+q)*tile;\n"
            + "  vec2 dx=vec2(1.,0.),dy=dx.yx;\n"
            + "  vec3 avg=(sampleFrame(at-dx)+sampleFrame(at+dx)+sampleFrame(at-dy)+sampleFrame(at+dy))*.25;\n"
            + "  int k=m.a%6;\n"
            + "  avg=permute(avg,m.a+(k==1?1:(k==2?-1:0)));\n"
            + "  float high=dot(c-avg,luma);\n"
            + "  return c+adjust.x*smoothstep(.008,.035,abs(high))*clamp(high,-.07,.07);\n"
            + "}\n"
            + "void main(){\n"
            + "  vec2 uv=(gl_FragCoord.xy-origin)/size;\n"
            + "  uv.y=1.-uv.y;\n"
            + "  if(uv.x<split){\n"
            + "    pixel=vec4(sampleFrame(area.xy+uv*area.zw),1.);\n"
            + "    return;\n"
            + "  }\n"
            + "  vec2 grid=vec2(textureSize(layoutMap,0));\n"
            + "  vec2 p=uv*grid;\n"
            + "  vec2 block=floor(p);\n"
            + "  vec2 q=fract(p);\n"
            + "  vec2 tile=area.zw*vec2(1.,44./45.)/grid;\n"
            + "  vec2 d=min(q,1.-q)*tile;\n"
            + "  float gap=min(d.x,d.y);\n"
            + "  float extra=smoothstep(.6,1.,adjust.y);\n"
            + "  float g=min(2.5+extra*.65,0.24*min(tile.x,tile.y));\n"
            + "  if(gap>=g||max(adjust.y,adjust.z)==0.){\n"
            + "    vec3 c=restoreTile(block,q,tile,0.,false);\n"
            + "    if(adjust.x>0.&&gap>max(2.5,g))c=sharpenTile(block,q,tile,c);\n"
            + "    pixel=vec4(c,1.);\n"
            + "    return;\n"
            + "  }\n"
            + "  vec3 inside=restoreTile(block,q,tile,g,true);\n"
            + "  vec3 c=inside;\n"
            + "  vec2 adj=clamp(block+sign(q-0.5),vec2(0.),grid-1.);\n"
            + "  vec2 t=min(vec2(1.),d/g);\n"
            + "  vec2 blend=0.5*(1.-t*t*t*t*(4.-3.*t))*abs(adj-block);\n"
            + "  float delta=0.;\n"
            + "  if(blend.x>0.){\n"
            + "    vec3 right=restoreTile(vec2(adj.x,block.y),vec2(1.-q.x,q.y),tile,g,true);\n"
            + "    delta=contrast(inside,right);\n"
            + "    c=mix(c,right,blend.x);\n"
            + "  }\n"
            + "  if(blend.y>0.){\n"
            + "    vec3 row=restoreTile(vec2(block.x,adj.y),vec2(q.x,1.-q.y),tile,g,true);\n"
            + "    delta=max(delta,contrast(inside,row));\n"
            + "    if(blend.x>0.)row=mix(row,restoreTile(adj,1.-q,tile,g,true),blend.x);\n"
            + "    c=mix(c,row,blend.y);\n"
            + "  }\n"
            + "  float seamGuard=mix(min(g,1.6),min(g,1.0),smoothstep(.04,.14,delta));\n"
            + "  vec3 nearEdge=restoreTile(block,q,tile,seamGuard,false);\n"
            + "  vec3 diff=nearEdge-c;\n"
            + "  float dy=dot(diff,luma);\n"
            + "  float flatSeam=1.-smoothstep(.03,.10,delta);\n"
            + "  float extremeLuma=max(1.-smoothstep(.08,.22,dot(c,luma)),smoothstep(.78,.92,dot(c,luma)));\n"
            + "  float flatSuppress=flatSeam*extremeLuma;\n"
            + "  float edgeSpike=smoothstep(.22,.33,abs(dy))*(1.-flatSuppress);\n"
            + "  float stroke=max(smoothstep(.075,.18,delta),edgeSpike);\n"
            + "  float tint=adjust.z*(1.-smoothstep(.04,.16,delta))*smoothstep(.02,.12,peak(abs(diff-dy)));\n"
            + "  nearEdge-=tint*(diff-dy);\n"
            + "  c=mix(c,nearEdge,stroke*(preserve>0. ? .96 : .78)*(1.-extra*.22));\n"
            + "  if(adjust.y<.6){\n"
            + "    vec3 raw=restoreTile(block,q,tile,0.,false);\n"
            + "    float denoise=adjust.z*(1.-smoothstep(.03,.12,delta));\n"
            + "    float keepClean=max(mix(denoise,1.,adjust.y/.6),flatSuppress);\n"
            + "    c=mix(raw,c,keepClean);\n"
            + "  }\n"
            + "  pixel=vec4(c,1.);\n"
            + "}\n";

    private static final String POST_PASS =
            "#version 300 es\n"
            + "precision highp float;\n"
            + "precision highp int;\n"
            + "precision highp sampler2D;\n"
            + "uniform sampler2D frame;\n"
            + "uniform vec2 size, origin;\n"
            + "uniform float enhance;\n"
            + "out vec4 pixel;\n"
            + "float peak3(vec3 v){return max(max(v.r,v.g),v.b);}\n"
            + "vec3 rgb2ycc(vec3 c){\n"
            + "  float y=dot(c,vec3(0.2126,0.7152,0.0722));\n"
            + "  return vec3(y,(c.b-y)*0.5389,(c.r-y)*0.6350);\n"
            + "}\n"
            + "vec3 ycc2rgb(vec3 ycc){\n"
            + "  float r=ycc.x+ycc.z*1.5748;\n"
            + "  float b=ycc.x+ycc.y*1.8556;\n"
            + "  float g=ycc.x-ycc.y*0.1873-ycc.z*0.4681;\n"
            + "  return clamp(vec3(r,g,b),0.,1.);\n"
            + "}\n"
            + "float hash12(vec2 p){\n"
            + "  vec3 p3=fract(vec3(p.xyx)*0.1031);\n"
            + "  p3+=dot(p3,p3.yzx+33.33);\n"
            + "  return fract((p3.x+p3.y)*p3.z);\n"
            + "}\n"
            + "void main(){\n"
            + "  ivec2 dim=textureSize(frame,0);\n"
            + "  ivec2 p=clamp(ivec2(gl_FragCoord.xy-origin),ivec2(0),dim-1);\n"
            + "  vec3 e=texelFetch(frame,p,0).rgb;\n"
            + "  float ye0=dot(e,vec3(0.2126,0.7152,0.0722));\n"
            + "  float sat0=peak3(e)-min(min(e.r,e.g),e.b);\n"
            + "  if(dim.x<1600&&ye0>0.01&&ye0<0.45&&sat0<0.35){\n"
            + "    vec3 u5=texelFetch(frame,clamp(p+ivec2(0,-5),ivec2(0),dim-1),0).rgb;\n"
            + "    vec3 d5=texelFetch(frame,clamp(p+ivec2(0,5),ivec2(0),dim-1),0).rgb;\n"
            + "    vec3 l5=texelFetch(frame,clamp(p+ivec2(-5,0),ivec2(0),dim-1),0).rgb;\n"
            + "    vec3 r5=texelFetch(frame,clamp(p+ivec2(5,0),ivec2(0),dim-1),0).rgb;\n"
            + "    float lu=dot(u5,vec3(0.2126,0.7152,0.0722)),ld=dot(d5,vec3(0.2126,0.7152,0.0722));\n"
            + "    float ll=dot(l5,vec3(0.2126,0.7152,0.0722)),lr=dot(r5,vec3(0.2126,0.7152,0.0722));\n"
            + "    float vMax=max(lu,ld);\n"
            + "    float hMax=max(ll,lr);\n"
            + "    if(vMax<0.085&&ye0>vMax+0.01){pixel=vec4((u5+d5)*0.5,1.);return;}\n"
            + "    if(hMax<0.085&&ye0>hMax+0.01){pixel=vec4((l5+r5)*0.5,1.);return;}\n"
            + "    if(min(min(lu,ld),min(ll,lr))<0.22){\n"
            + "      vec3 tl=texelFetch(frame,clamp(p+ivec2(-5,-5),ivec2(0),dim-1),0).rgb;\n"
            + "      vec3 tr=texelFetch(frame,clamp(p+ivec2(5,-5),ivec2(0),dim-1),0).rgb;\n"
            + "      vec3 bl=texelFetch(frame,clamp(p+ivec2(-5,5),ivec2(0),dim-1),0).rgb;\n"
            + "      vec3 br=texelFetch(frame,clamp(p+ivec2(5,5),ivec2(0),dim-1),0).rgb;\n"
            + "      float dMax=max(max(dot(tl,vec3(0.2126,0.7152,0.0722)),dot(tr,vec3(0.2126,0.7152,0.0722))),max(dot(bl,vec3(0.2126,0.7152,0.0722)),dot(br,vec3(0.2126,0.7152,0.0722))));\n"
            + "      if(dMax<0.085&&ye0>dMax+0.01){pixel=vec4((tl+tr+bl+br)*0.25,1.);return;}\n"
            + "    }\n"
            + "  }\n"
            + "  if(enhance<=0.001){pixel=vec4(e,1.);return;}\n"
            + "  vec3 b=texelFetch(frame,clamp(p+ivec2(0,-1),ivec2(0),dim-1),0).rgb;\n"
            + "  vec3 d=texelFetch(frame,clamp(p+ivec2(-1,0),ivec2(0),dim-1),0).rgb;\n"
            + "  vec3 f=texelFetch(frame,clamp(p+ivec2(1,0),ivec2(0),dim-1),0).rgb;\n"
            + "  vec3 h=texelFetch(frame,clamp(p+ivec2(0,1),ivec2(0),dim-1),0).rgb;\n"
            + "  float ye=dot(e,vec3(0.2126,0.7152,0.0722));\n"
            + "  float darkMask=1.-smoothstep(0.06,0.26,ye);\n"
            + "  // 1. Pure luma-guided 4:2:0 chroma sharpening (Y luma 100% untouched)\n"
            + "  vec3 yE=rgb2ycc(e); vec3 yB=rgb2ycc(b); vec3 yD=rgb2ycc(d); vec3 yF=rgb2ycc(f); vec3 yH=rgb2ycc(h);\n"
            + "  float cInv=1./(0.03*0.03);\n"
            + "  float lB=exp(-(yB.x-yE.x)*(yB.x-yE.x)*cInv);\n"
            + "  float lD=exp(-(yD.x-yE.x)*(yD.x-yE.x)*cInv);\n"
            + "  float lF=exp(-(yF.x-yE.x)*(yF.x-yE.x)*cInv);\n"
            + "  float lH=exp(-(yH.x-yE.x)*(yH.x-yE.x)*cInv);\n"
            + "  vec2 guidedCC=(yE.yz+yB.yz*lB+yD.yz*lD+yF.yz*lF+yH.yz*lH)/(1.+lB+lD+lF+lH);\n"
            + "  vec2 avgCC=(yB.yz+yD.yz+yF.yz+yH.yz)*0.25;\n"
            + "  vec2 sharpCC=clamp(guidedCC+(guidedCC-avgCC)*0.35,vec2(-0.5),vec2(0.5));\n"
            + "  vec3 recon=ycc2rgb(vec3(yE.x,mix(yE.yz,sharpCC,0.65)));\n"
            + "  // 2. mpv-style dark-only 4-tap edge-preserving deband/deblock (never touches subtitles/faces)\n"
            + "  float n1=0.; float n2=0.;\n"
            + "  if(darkMask>0.01){\n"
            + "    n1=hash12(gl_FragCoord.xy);\n"
            + "    n2=hash12(gl_FragCoord.xy+vec2(17.3,31.7));\n"
            + "    ivec2 off=ivec2(int(2.+4.*n1),int(2.+4.*n2));\n"
            + "    vec3 t1=texelFetch(frame,clamp(p+off,ivec2(0),dim-1),0).rgb;\n"
            + "    vec3 t2=texelFetch(frame,clamp(p-off,ivec2(0),dim-1),0).rgb;\n"
            + "    vec3 t3=texelFetch(frame,clamp(p+ivec2(off.x,-off.y),ivec2(0),dim-1),0).rgb;\n"
            + "    vec3 t4=texelFetch(frame,clamp(p+ivec2(-off.x,off.y),ivec2(0),dim-1),0).rgb;\n"
            + "    vec3 avg4=(t1+t2+t3+t4)*0.25;\n"
            + "    float mDiff=max(max(peak3(abs(t1-recon)),peak3(abs(t2-recon))),max(peak3(abs(t3-recon)),peak3(abs(t4-recon))));\n"
            + "    float dbW=(1.-smoothstep(0.012,0.032,mDiff))*darkMask*0.75;\n"
            + "    recon=mix(recon,avg4,dbW);\n"
            + "  }\n"
            + "  // 3. Linear-light AMD FidelityFX CAS micro-contrast (natural filmic edges, zero halo)\n"
            + "  vec3 eL=recon*recon; vec3 bL=b*b; vec3 dL=d*d; vec3 fL=f*f; vec3 hL=h*h;\n"
            + "  vec3 mn=min(min(min(dL,eL),min(fL,bL)),hL);\n"
            + "  vec3 mx=max(max(max(dL,eL),max(fL,bL)),hL);\n"
            + "  vec3 rcpMx=1./max(mx,vec3(1e-5));\n"
            + "  vec3 amp=sqrt(clamp(min(mn,2.-mx)*rcpMx,0.,1.));\n"
            + "  float peak=-1./mix(8.5,5.8,clamp(enhance,0.,1.));\n"
            + "  vec3 w=amp*peak;\n"
            + "  vec3 rcpW=1./(1.+4.*w);\n"
            + "  float shadowGuard=smoothstep(0.03,0.14,ye);\n"
            + "  vec3 sharpL=clamp((eL+(bL+dL+fL+hL)*w)*rcpW,0.,1.);\n"
            + "  vec3 outCol=mix(recon,sqrt(sharpL),0.40+0.60*shadowGuard);\n"
            + "  // 4. Subtle triangular dither strictly in dark areas to prevent 8-bit banding\n"
            + "  if(darkMask>0.01){\n"
            + "    float tri=(n1+n2-1.)/255.;\n"
            + "    outCol=clamp(outCol+tri*(0.65*darkMask),0.,1.);\n"
            + "  }\n"
            + "  pixel=vec4(outCol,1.);\n"
            + "}\n";


    public static final class DrawResult {
        public final String issue;
        public final String id;
        public final int width;
        public final int height;
        public final boolean used169Fit;
        public final int copies;

        public DrawResult(String issue, String id, int width, int height) {
            this(issue, id, width, height, false, 0);
        }

        public DrawResult(String issue, String id, int width, int height, boolean used169Fit) {
            this(issue, id, width, height, used169Fit, 0);
        }

        public DrawResult(String issue, String id, int width, int height, boolean used169Fit, int copies) {
            this.issue = issue;
            this.id = id;
            this.width = width;
            this.height = height;
            this.used169Fit = used169Fit;
            this.copies = copies;
        }
    }

    private static final class ProbeOutcome {
        String issue;
        String id;
        boolean fine;
        boolean detected;
        int copies;
    }

    private static final class ProgramInfo {
        int program;
        int uSize;
        int uOrigin;
        int uArea;
        int uSplit;
        int uInset;
        int uAdjust;
        int uPreserve;
    }

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private EGLConfig eglConfig = null;
    private SurfaceTexture currentSurface = null;
    private int sourceW = 0;
    private int sourceH = 0;
    private boolean initialized = false;
    private boolean contextCurrent = false;
    private boolean hasShaderOverride = false;

    private ProgramInfo sampleProg;
    private ProgramInfo displayProg;
    private ProgramInfo postProg;
    private int uPostEnhance = -1;
    private int sourceTex;
    private int inverseTex;
    private int markerTex;
    private int restoreTex;
    private int restoreW;
    private int restoreH;
    private int fbo;

    private final ByteBuffer markerBuf = ByteBuffer.allocateDirect(80 * 4).order(ByteOrder.nativeOrder());
    private final byte[] rowBytes = new byte[80 * 4];
    private final int[] rowUnsigned = new int[80 * 4];
    private int[] markerRows = null;
    private String uploadedTableId = null;
    private float activeInset = 2.5f;
    private final XingzhiScriptRuntime.JsMarkerEngine jsMarkerEngine = new XingzhiScriptRuntime.JsMarkerEngine();

    public boolean init(SurfaceTexture surfaceTexture) {
        release();
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false;
            int[] version = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false;

            int[] configAttribs = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                return false;
            }
            int[] ctxAttribs = {
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                    EGL14.EGL_NONE
            };
            eglConfig = configs[0];
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false;

            int[] surfAttribs = {EGL14.EGL_NONE};
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surfaceTexture, surfAttribs, 0);
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false;

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false;
            contextCurrent = true;

            GLES30.glDisable(GLES30.GL_DITHER);
            XingzhiScriptRuntime.Snapshot snap = XingzhiScriptRuntime.get(null);
            activeInset = snap.inset;
            hasShaderOverride = false;
            if (snap.hasShaderOverride) {
                sampleProg = buildProgram(snap.fragmentCommon + snap.samplePass);
                displayProg = buildProgram(snap.fragmentCommon + snap.displayPass);
                if (sampleProg == null || displayProg == null) {
                    Log.w(TAG, "Imported shader failed to compile, falling back to built-in 2.1.1");
                    sampleProg = buildProgram(FRAGMENT_COMMON + SAMPLE_PASS);
                    displayProg = buildProgram(FRAGMENT_COMMON + DISPLAY_PASS);
                } else {
                    hasShaderOverride = true;
                    Log.i(TAG, "Loaded hot-updated Xingzhi shader v" + snap.version);
                }
            } else {
                sampleProg = buildProgram(FRAGMENT_COMMON + SAMPLE_PASS);
                displayProg = buildProgram(FRAGMENT_COMMON + DISPLAY_PASS);
            }
            if (sampleProg == null || displayProg == null) return false;
            if (snap.jsMarkerReady && snap.readMarkerJs != null) {
                jsMarkerEngine.init(snap.readMarkerJs);
            }

            postProg = buildProgram(POST_PASS);
            if (postProg != null) {
                uPostEnhance = GLES30.glGetUniformLocation(postProg.program, "enhance");
            }
            sourceTex = createTexture();
            inverseTex = createTexture();
            markerTex = createTexture();
            restoreTex = createTexture();
            restoreW = 0;
            restoreH = 0;

            int[] fbos = new int[1];
            GLES30.glGenFramebuffers(1, fbos, 0);
            fbo = fbos[0];

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, markerTex);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 80, 1, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);

            ByteBuffer onePx = ByteBuffer.allocateDirect(4);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inverseTex);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 1, 1, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, onePx);

            currentSurface = surfaceTexture;
            sourceW = 0;
            sourceH = 0;
            uploadedTableId = null;
            initialized = true;
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "EGL/GLES3 init failed", t);
            release();
            return false;
        }
    }

    public boolean isInitialized() {
        return initialized;
    }

    public void updateSurface(SurfaceTexture surfaceTexture) {
        if (surfaceTexture == null) return;
        if (!initialized || eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT || eglConfig == null) {
            init(surfaceTexture);
            return;
        }
        try {
            contextCurrent = false;
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            int[] surfAttribs = {EGL14.EGL_NONE};
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surfaceTexture, surfAttribs, 0);
            if (eglSurface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                init(surfaceTexture);
            } else {
                contextCurrent = true;
                currentSurface = surfaceTexture;
            }
        } catch (Throwable t) {
            init(surfaceTexture);
        }
    }

    private void sampleMarkerFromBitmap(Bitmap source, int bw, int bh,
                                        float ax, float ay, float aw, float ah) {
        final int maxX = bw - 1, maxY = bh - 1;
        final float inv80 = 1f / 80f, inv45 = 1f / 45f;
        final int py0 = Math.max(0, Math.min(maxY, (int) Math.floor(ay + ah * (0.5f - 0.19f) * inv45)));
        final int py1 = Math.max(0, Math.min(maxY, (int) Math.floor(ay + ah * 0.5f * inv45)));
        final int py2 = Math.max(0, Math.min(maxY, (int) Math.floor(ay + ah * (0.5f + 0.19f) * inv45)));
        if (markerRows == null || markerRows.length < bw * 3) {
            markerRows = new int[bw * 3];
        }
        source.getPixels(markerRows, 0, bw, 0, py0, bw, 1);
        source.getPixels(markerRows, bw, bw, 0, py1, bw, 1);
        source.getPixels(markerRows, bw * 2, bw, 0, py2, bw, 1);
        final int off1 = bw, off2 = bw * 2;
        for (int x = 0; x < 80; x++) {
            float fx = x + 0.5f;
            int px0 = Math.max(0, Math.min(maxX, (int) Math.floor(ax + aw * (fx - 0.19f) * inv80)));
            int px1 = Math.max(0, Math.min(maxX, (int) Math.floor(ax + aw * fx * inv80)));
            int px2 = Math.max(0, Math.min(maxX, (int) Math.floor(ax + aw * (fx + 0.19f) * inv80)));
            int r = 0, g = 0, b = 0, c;
            c = markerRows[px0]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            c = markerRows[px1]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            c = markerRows[px2]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            c = markerRows[off1 + px0]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            c = markerRows[off1 + px1]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            c = markerRows[off1 + px2]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            c = markerRows[off2 + px0]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            c = markerRows[off2 + px1]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            c = markerRows[off2 + px2]; r += (c >> 16) & 0xFF; g += (c >> 8) & 0xFF; b += c & 0xFF;
            int idx = x * 4;
            rowBytes[idx] = (byte) ((r + 4) / 9);
            rowBytes[idx + 1] = (byte) ((g + 4) / 9);
            rowBytes[idx + 2] = (byte) ((b + 4) / 9);
            rowBytes[idx + 3] = (byte) 255;
        }
    }

    private ProbeOutcome probeMarker(Bitmap source, int bw, int bh,
                                     float ax, float ay, float aw, float ah,
                                     Map<String, byte[]> tables, Set<String> wantIds, String sessionKey) {
        if (!hasShaderOverride && source != null) {
            sampleMarkerFromBitmap(source, bw, bh, ax, ay, aw, ah);
        } else {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, markerTex, 0);
            GLES30.glViewport(0, 0, 80, 1);
            GLES30.glUseProgram(sampleProg.program);
            GLES30.glUniform2f(sampleProg.uSize, 80f, 1f);
            GLES30.glUniform4f(sampleProg.uArea, ax, ay, aw, ah);
            if (sampleProg.uSplit >= 0) GLES30.glUniform1f(sampleProg.uSplit, 0f);
            if (sampleProg.uInset >= 0) GLES30.glUniform1f(sampleProg.uInset, 0f);
            if (sampleProg.uAdjust >= 0) GLES30.glUniform3f(sampleProg.uAdjust, 0f, 0f, 0f);
            if (sampleProg.uPreserve >= 0) GLES30.glUniform1f(sampleProg.uPreserve, 0f);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTex);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
            markerBuf.rewind();
            GLES30.glReadPixels(0, 0, 80, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, markerBuf);
            markerBuf.rewind();
            markerBuf.get(rowBytes);
        }

        boolean localMode = (sessionKey != null && !sessionKey.isEmpty());
        if (!localMode) {
            for (int idx = 0; idx < rowBytes.length; idx++) {
                rowUnsigned[idx] = rowBytes[idx] & 0xFF;
            }
            XingzhiScriptRuntime.MarkerBridgeResult jsRes = jsMarkerEngine.run(rowUnsigned, tables, wantIds);
            if (jsRes != null) {
                ProbeOutcome out = new ProbeOutcome();
                out.issue = jsRes.issue;
                out.id = jsRes.id;
                out.fine = jsRes.fine;
                out.detected = jsRes.detected;
                return out;
            }
        }

        wantIds.clear();
        List<byte[]> codes = new ArrayList<>(2);
        boolean detected = false;
        for (int half = 0; half < 2; half++) {
            byte[] data = new byte[5];
            int hi = 0, lo = 0;
            boolean clear = true;
            for (int i = 0; i < 40; i++) {
                int j = (half * 40 + i) * 4;
                int avg = ((rowBytes[j] & 0xFF) + (rowBytes[j + 1] & 0xFF) + (rowBytes[j + 2] & 0xFF)) / 3;
                if (avg > 84 && avg < 171) clear = false;
                if (avg >= 128) {
                    data[i >> 3] |= (byte) (128 >> (i % 8));
                    hi++;
                } else {
                    lo++;
                }
            }
            if (!clear || hi == 0 || lo == 0) continue;
            detected = true;
            String id = toHex(data);
            wantIds.add(id);
            if (localMode || tables.containsKey(id)) {
                codes.add(data);
            }
        }

        ProbeOutcome out = new ProbeOutcome();
        out.detected = detected;
        out.copies = codes.size();
        if (wantIds.size() > 1) {
            out.issue = "conflict";
        } else if (codes.isEmpty()) {
            out.issue = detected ? "missing" : "marker";
        } else if (codes.size() == 2 && !Arrays.equals(codes.get(0), codes.get(1))) {
            out.issue = "marker";
        } else {
            byte[] code = codes.get(0);
            out.fine = (code[0] & 0x80) != 0;
            out.id = toHex(code);
            if (localMode && !tables.containsKey(out.id)) {
                if (!XingzhiWeave.check(sessionKey, code)) {
                    out.issue = "key";
                    return out;
                }
                int nonce = ((code[0] & 0x7F) << 16) | ((code[1] & 0xFF) << 8) | (code[2] & 0xFF);
                byte[] inv = XingzhiWeave.inverseMap(sessionKey, nonce, out.fine);
                if (tables.size() >= 4) {
                    synchronized (tables) {
                        java.util.Iterator<String> it = tables.keySet().iterator();
                        if (it.hasNext()) {
                            it.next();
                            it.remove();
                        }
                    }
                }
                tables.put(out.id, inv);
            }
        }
        return out;
    }

    public DrawResult draw(Bitmap source, float cropX, float cropY, float cropW, float cropH,
                           Map<String, byte[]> tables, Set<String> wantIds) {
        return draw(source, cropX, cropY, cropW, cropH, tables, wantIds, true);
    }

    public DrawResult draw(Bitmap source, float cropX, float cropY, float cropW, float cropH,
                           Map<String, byte[]> tables, Set<String> wantIds, boolean preserve) {
        return draw(source, cropX, cropY, cropW, cropH, tables, wantIds, preserve, null);
    }

    public DrawResult draw(Bitmap source, float cropX, float cropY, float cropW, float cropH,
                           Map<String, byte[]> tables, Set<String> wantIds, boolean preserve,
                           Map<String, float[]> regions) {
        return draw(source, cropX, cropY, cropW, cropH, tables, wantIds, preserve, regions, null);
    }

    public DrawResult draw(Bitmap source, float cropX, float cropY, float cropW, float cropH,
                           Map<String, byte[]> tables, Set<String> wantIds, boolean preserve,
                           Map<String, float[]> regions, String sessionKey) {
        return draw(source, cropX, cropY, cropW, cropH, tables, wantIds, preserve, regions, sessionKey, true);
    }

    public DrawResult draw(Bitmap source, float cropX, float cropY, float cropW, float cropH,
                           Map<String, byte[]> tables, Set<String> wantIds, boolean preserve,
                           Map<String, float[]> regions, String sessionKey, boolean enhance) {
        return draw(source, cropX, cropY, cropW, cropH, tables, wantIds, preserve ? 1 : 2, regions, sessionKey, enhance);
    }

    public DrawResult draw(Bitmap source, float cropX, float cropY, float cropW, float cropH,
                           Map<String, byte[]> tables, Set<String> wantIds, int detailMode,
                           Map<String, float[]> regions, String sessionKey, boolean enhance) {
        if (!initialized || source == null || source.isRecycled()) {
            return new DrawResult("error", null, 0, 0);
        }
        try {
            int bw = source.getWidth(), bh = source.getHeight();
            if (bw <= 0 || bh <= 0) return new DrawResult("error", null, 0, 0);
            float ax = cropX * bw, ay = cropY * bh, aw = cropW * bw, ah = cropH * bh;
            boolean uploaded = false;
            if (hasShaderOverride) {
                if (!contextCurrent) {
                    if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext))
                        return new DrawResult("error", null, 0, 0);
                    contextCurrent = true;
                }
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTex);
                if (bw == sourceW && bh == sourceH) GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, source);
                else { GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, source, 0); sourceW = bw; sourceH = bh; }
                uploaded = true;
            }
            boolean used169Fit = false;
            ProbeOutcome probe = probeMarker(source, bw, bh, ax, ay, aw, ah, tables, wantIds, sessionKey);
            if ("marker".equals(probe.issue)) {
                float ratio = (float) bw / bh, target = 16f / 9f;
                if (Math.abs(ratio - target) > 0.03f) {
                    float fx = 0f, fy = 0f, fw = 1f, fh = 1f;
                    if (ratio > target) { fw = target / ratio; fx = (1f - fw) * 0.5f; }
                    else { fh = ratio / target; fy = (1f - fh) * 0.5f; }
                    float fax = (fx + cropX * fw) * bw, fay = (fy + cropY * fh) * bh;
                    float faw = (cropW * fw) * bw, fah = (cropH * fh) * bh;
                    ProbeOutcome alt = probeMarker(source, bw, bh, fax, fay, faw, fah, tables, wantIds, sessionKey);
                    if (alt.issue == null || alt.detected) {
                        probe = alt; ax = fax; ay = fay; aw = faw; ah = fah; used169Fit = true;
                    }
                }
            }
            int outW = Math.round(aw), outH = Math.round(ah);
            if (probe.issue == null && probe.id != null && regions != null) {
                float[] known = regions.get(probe.id);
                if (known != null && known.length >= 4 && (
                        Math.abs(known[0] - cropX) > 0.000001f || Math.abs(known[1] - cropY) > 0.000001f
                        || Math.abs(known[2] - cropW) > 0.000001f || Math.abs(known[3] - cropH) > 0.000001f)) {
                    if (uploaded) GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
                    return new DrawResult("region", probe.id, outW, outH, used169Fit);
                }
            }
            if (probe.issue != null) {
                if (uploaded) GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
                return new DrawResult(probe.issue, null, outW, outH, used169Fit, probe.copies);
            }
            String id = probe.id;
            boolean fine = probe.fine;
            byte[] tableBytes = tables.get(id);
            if (tableBytes == null) {
                if (uploaded) GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
                return new DrawResult("missing", id, outW, outH, used169Fit);
            }
            if (!contextCurrent) {
                if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext))
                    return new DrawResult("error", null, 0, 0);
                contextCurrent = true;
            }
            if (!uploaded) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTex);
                if (bw == sourceW && bh == sourceH) GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, source);
                else { GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, source, 0); sourceW = bw; sourceH = bh; }
            }

            if (!id.equals(uploadedTableId)) {
                int mapW = fine ? 80 : 40;
                int mapH = fine ? 44 : 22;
                if (tableBytes.length == mapW * mapH * 4) {
                    ByteBuffer mapBuf = ByteBuffer.allocateDirect(tableBytes.length);
                    mapBuf.put(tableBytes);
                    mapBuf.position(0);
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inverseTex);
                    GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, mapW, mapH, 0,
                            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, mapBuf);
                    uploadedTableId = id;
                }
            }

            int[] dims = new int[2];
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, dims, 0);
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, dims, 1);
            int surfW = Math.max(1, dims[0]);
            int surfH = Math.max(1, dims[1]);

            boolean usePost = postProg != null && restoreTex != 0 && (enhance || surfW < 1600);
            if (usePost) {
                ensureRestoreTex(surfW, surfH);
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                        GLES30.GL_TEXTURE_2D, restoreTex, 0);
            } else {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            }
            GLES30.glViewport(0, 0, surfW, surfH);
            GLES30.glUseProgram(displayProg.program);
            GLES30.glUniform2f(displayProg.uSize, surfW, surfH);
            if (displayProg.uOrigin >= 0) GLES30.glUniform2f(displayProg.uOrigin, 0f, 0f);
            GLES30.glUniform4f(displayProg.uArea, ax, ay, aw, ah);
            if (displayProg.uSplit >= 0) GLES30.glUniform1f(displayProg.uSplit, 0f);
            if (displayProg.uInset >= 0) GLES30.glUniform1f(displayProg.uInset, activeInset);
            boolean preserve = (detailMode != 2);
            float softness = (detailMode == 0) ? 0.40f : (detailMode == 1 ? 0.60f : 0.85f);
            float denoise = (detailMode == 0) ? 0.20f : (detailMode == 1 ? 0.30f : 0.45f);
            if (displayProg.uAdjust >= 0) {
                GLES30.glUniform3f(displayProg.uAdjust, 0f, softness, denoise);
            }
            if (displayProg.uPreserve >= 0) GLES30.glUniform1f(displayProg.uPreserve, preserve ? 1f : 0f);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTex);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inverseTex);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);

            if (usePost) {
                runPostPass(surfW, surfH, enhance ? detailMode : -1);
            }

            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
            return new DrawResult(null, id, outW, outH, used169Fit, probe.copies);
        } catch (Throwable t) {
            contextCurrent = false;
            Log.w(TAG, "draw error", t);
            return new DrawResult("error", null, 0, 0);
        }
    }

    private void ensureRestoreTex(int w, int h) {
        if (restoreW != w || restoreH != h) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, restoreTex);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
            restoreW = w;
            restoreH = h;
        }
    }

    private void runPostPass(int vw, int vh, int detailMode) {
        float enhVal = (detailMode < 0) ? 0f : ((detailMode == 0) ? 0.70f : (detailMode == 1 ? 0.65f : 0.45f));
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glViewport(0, 0, vw, vh);
        GLES30.glUseProgram(postProg.program);
        if (postProg.uSize >= 0) GLES30.glUniform2f(postProg.uSize, vw, vh);
        if (postProg.uOrigin >= 0) GLES30.glUniform2f(postProg.uOrigin, 0f, 0f);
        if (uPostEnhance >= 0) GLES30.glUniform1f(uPostEnhance, enhVal);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, restoreTex);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
    }

    public void releaseIfMatches(SurfaceTexture surfaceTexture) {
        if (surfaceTexture != null && surfaceTexture == currentSurface) {
            release();
        }
    }

    public void release() {
        jsMarkerEngine.release();
        initialized = false;
        contextCurrent = false;
        hasShaderOverride = false;
        currentSurface = null;
        sourceW = 0;
        sourceH = 0;
        uploadedTableId = null;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglTerminate(eglDisplay);
            } catch (Throwable ignored) {}
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
        eglConfig = null;
        sampleProg = null;
        displayProg = null;
        postProg = null;
        uPostEnhance = -1;
        restoreTex = 0;
        restoreW = 0;
        restoreH = 0;
    }

    private ProgramInfo buildProgram(String fragSrc) {
        int vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc);
        if (vs == 0 || fs == 0) return null;
        int prog = GLES30.glCreateProgram();
        GLES30.glAttachShader(prog, vs);
        GLES30.glAttachShader(prog, fs);
        GLES30.glLinkProgram(prog);
        GLES30.glDeleteShader(vs);
        GLES30.glDeleteShader(fs);
        int[] linked = new int[1];
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            Log.e(TAG, "Program link error: " + GLES30.glGetProgramInfoLog(prog));
            GLES30.glDeleteProgram(prog);
            return null;
        }
        GLES30.glUseProgram(prog);
        ProgramInfo info = new ProgramInfo();
        info.program = prog;
        info.uSize = GLES30.glGetUniformLocation(prog, "size");
        info.uOrigin = GLES30.glGetUniformLocation(prog, "origin");
        info.uArea = GLES30.glGetUniformLocation(prog, "area");
        info.uSplit = GLES30.glGetUniformLocation(prog, "split");
        info.uInset = GLES30.glGetUniformLocation(prog, "inset");
        info.uAdjust = GLES30.glGetUniformLocation(prog, "adjust");
        info.uPreserve = GLES30.glGetUniformLocation(prog, "preserve");
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "frame"), 0);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "layoutMap"), 1);
        return info;
    }

    private int compileShader(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Shader compile error: " + GLES30.glGetShaderInfoLog(s));
            GLES30.glDeleteShader(s);
            return 0;
        }
        return s;
    }

    private int createTexture() {
        int[] ids = new int[1];
        GLES30.glGenTextures(1, ids, 0);
        int id = ids[0];
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return id;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
