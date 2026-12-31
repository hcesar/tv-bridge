from PIL import Image, ImageDraw
import pathlib
base=pathlib.Path(__file__).resolve().parent.parent/"app/res"
def draw(size,banner=False):
    W,H=(320,180) if banner else (size,size)
    im=Image.new('RGBA',(W,H),(0,0,0,0)); d=ImageDraw.Draw(im)
    # gradient-ish background
    for y in range(H):
        t=y/H; d.line([(0,y),(W,y)],fill=(int(10+20*t),int(70+40*t),int(90+50*t),255))
    if not banner:
        mask=Image.new('L',(W,H),0); ImageDraw.Draw(mask).rounded_rectangle([0,0,W-1,H-1],radius=W//5,fill=255)
        im.putalpha(mask); d=ImageDraw.Draw(im)
    s=min(W,H); cx,cy=W//2,H//2
    tw,th=s*0.62,s*0.44; x0,y0=cx-tw/2,cy-th/2-s*0.04
    d.rounded_rectangle([x0,y0,x0+tw,y0+th],radius=s*0.05,outline=(255,255,255,255),width=max(3,int(s*0.035)))
    # play
    px,py=cx-s*0.07,cy-s*0.04
    d.polygon([(px,py-s*0.11),(px,py+s*0.11),(px+s*0.19,py)],fill=(255,209,102,255))
    # bridge arc + pillars under TV
    ay=cy+s*0.30
    d.arc([cx-s*0.34,ay-s*0.22,cx+s*0.34,ay+s*0.22],start=200,end=340,fill=(255,255,255,255),width=max(3,int(s*0.03)))
    for dx in (-0.24,0,0.24):
        d.line([(cx+dx*s,ay-s*0.02),(cx+dx*s,ay+s*0.10)],fill=(255,255,255,255),width=max(2,int(s*0.022)))
    return im
for name,sz in [('mdpi',48),('hdpi',72),('xhdpi',96),('xxhdpi',144),('xxxhdpi',192)]:
    p=base/f"mipmap-{name}"; p.mkdir(parents=True,exist_ok=True)
    draw(sz*4).resize((sz,sz),Image.LANCZOS).save(p/"ic_launcher.png")
p=base/"drawable-xhdpi"; p.mkdir(parents=True,exist_ok=True)
draw(0,True).resize((320,180),Image.LANCZOS).save(p/"banner.png")
draw(512).save(pathlib.Path(__file__).resolve().parent.parent/"icon.png")
print('icon ok')
