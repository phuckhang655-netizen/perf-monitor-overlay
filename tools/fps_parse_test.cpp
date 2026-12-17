// Host-side test: g++ -std=c++17 -I app/src/main/cpp tools/fps_parse_test.cpp -o /tmp/fps_test && /tmp/fps_test
#include <cstdio>
#include <cassert>
#include <cmath>
#include "fps_parse.h"
using namespace fpsparse;
int main(){
  // layer names
  assert(extract_layer_exact("RequestedLayerState{SurfaceView[com.g/com.g.Main](BLAST)#4821 parentId=4820 relativeParentId=none isRelative=0}")=="SurfaceView[com.g/com.g.Main](BLAST)#4821");
  assert(extract_layer_exact("com.g/com.g.Main#0")=="com.g/com.g.Main#0");
  assert(extract_layer_exact("  Task=12#33  ")=="Task=12#33");
  assert(strip_layer_id("Foo#12")=="Foo" && strip_layer_id("Foo")=="Foo" && strip_layer_id("A#b")=="A#b");
  assert(shell_quote("a'b")=="'a'\\''b'");
  // 60fps for 1s + pending rows + zero padding
  std::string out="16666667\n0 0 0\n";
  long long base=5000000000000LL, step=16666667LL;
  for(int i=0;i<120;i++){ long long t=base+i*step; out+=std::to_string(t-1000)+" "+std::to_string(t)+" "+std::to_string(t-500)+"\n"; }
  out+="9223372036854775807 9223372036854775807 9223372036854775807\n";
  auto ts=parse_latency(out); assert(ts.size()==120);
  long long last=ts.back();
  auto r=compute_fps(ts,last+5000000); printf("60fps -> %.2f (frames=%d)\n",r.fps,r.frames); assert(std::fabs(r.fps-60.0)<0.5);
  // 30fps
  std::string o2="33333333\n"; for(int i=0;i<60;i++){long long t=base+i*33333333LL;o2+="0 "+std::to_string(t)+" 0\n";}
  auto t2=parse_latency(o2); auto r2=compute_fps(t2,t2.back()+1000000); printf("30fps -> %.2f\n",r2.fps); assert(std::fabs(r2.fps-30.0)<0.5);
  // idle
  auto r3=compute_fps(ts,last+3000000000LL); printf("idle -> %.2f\n",r3.fps); assert(r3.fps==0.0);
  // empty / header only
  auto r4=compute_fps(parse_latency("16666667\n"),last); assert(r4.fps==-1.0);
  // variable: 45fps
  std::string o5="x\n"; for(int i=0;i<90;i++){long long t=base+(long long)(i*22222222LL);o5+="0 "+std::to_string(t)+" 0\n";}
  auto t5=parse_latency(o5); auto r5=compute_fps(t5,t5.back()+1000); printf("45fps -> %.2f\n",r5.fps); assert(std::fabs(r5.fps-45.0)<0.5);
  puts("ALL OK"); }
