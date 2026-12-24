from PIL import Image, ImageDraw
import math
S=1024; SS=4; W=S*SS
img=Image.new('RGB',(W,W),(10,18,32))
d=ImageDraw.Draw(img,'RGBA')
# vertical gradient bg
for y in range(W):
    t=y/W
    r=int(8+10*t); g=int(20+18*t); b=int(38+30*(1-t))
    d.line([(0,y),(W,y)],fill=(r,g,b))
cx=cy=W//2
# glow
for i in range(60,0,-1):
    a=int(90*(1-i/60))
    rad=int(W*0.36*i/60)+int(W*0.05)
    d.ellipse([cx-rad,cy-rad,cx+rad,cy+rad],fill=(20,180,200,a//6))
# strap hints
sw=int(W*0.20); sh=int(W*0.16)
for yy in (cy-int(W*0.50), cy+int(W*0.34)):
    d.rounded_rectangle([cx-sw//2,yy,cx+sw//2,yy+sh],radius=int(W*0.04),fill=(28,52,78,255))
# watch ring gradient-ish: multiple arcs
R=int(W*0.315); lw=int(W*0.045)
for ang in range(360):
    t=ang/360
    # teal -> green -> cyan around
    r=int(30+40*math.sin(t*6.28)); g=int(200+40*math.cos(t*6.28)); b=int(190-60*math.sin(t*6.28))
    d.arc([cx-R,cy-R,cx+R,cy+R],start=ang,end=ang+2,fill=(max(0,min(255,r)),max(0,min(255,g)),max(0,min(255,b)),255),width=lw)
# inner face
Ri=R-lw//2
d.ellipse([cx-Ri,cy-Ri,cx+Ri,cy+Ri],fill=(12,26,44,255))
# crown
d.rounded_rectangle([cx+R-lw//3,cy-int(W*0.035),cx+R+int(W*0.035),cy+int(W*0.035)],radius=int(W*0.015),fill=(45,212,191,255))
# waveform bars
heights=[0.10,0.20,0.34,0.48,0.62,0.48,0.34,0.20,0.10]
bw=int(W*0.038); gap=int(W*0.028)
total=len(heights)*bw+(len(heights)-1)*gap
x=cx-total//2
for i,h in enumerate(heights):
    bh=int(W*h*0.62)
    t=i/(len(heights)-1)
    col=(int(45+30*t),int(212-20*t),int(191+40*t),255)
    d.rounded_rectangle([x,cy-bh//2,x+bw,cy+bh//2],radius=bw//2,fill=col)
    x+=bw+gap
img=img.resize((S,S),Image.LANCZOS)
img.save('/tmp/icon/AppIcon-1024.png')
print('ok')
