"""Диафильмы: обработка кадров одного фильма (вариант «natural»).

python worker.py <папка фильма>   — src/NNN.img -> out/NNN.jpg, готовые кадры пропускаются.
Запускается службой server.py отдельным процессом: после фильма он завершается и отдаёт память.
Коды выхода: 0 — всё готово, 2 — кадр не читается (последняя строка вывода — причина).
"""
import sys, os, time, cv2, numpy as np, torch, torch.nn as nn, torch.nn.functional as F
HERE=os.path.dirname(os.path.abspath(__file__))
MAX_PIXELS=1600*1200      # кадры крупнее уменьшаются перед обработкой: на выходе размер всё равно вдвое больше
STRIP=1024*1100           # до этого размера кадр идёт целиком, крупнее — полосами, чтобы хватило памяти
PAD=20                    # запас полосы больше поля зрения сети (18 точек), поэтому швов нет
class SRVGGNetCompact(nn.Module):   # архитектура из Real-ESRGAN (BSD-3)
    def __init__(self, num_in_ch=3, num_out_ch=3, num_feat=64, num_conv=16, upscale=4):
        super().__init__(); self.upscale = upscale
        self.body = nn.ModuleList([nn.Conv2d(num_in_ch, num_feat, 3, 1, 1), nn.PReLU(num_parameters=num_feat)])
        for _ in range(num_conv):
            self.body.append(nn.Conv2d(num_feat, num_feat, 3, 1, 1)); self.body.append(nn.PReLU(num_parameters=num_feat))
        self.body.append(nn.Conv2d(num_feat, num_out_ch * upscale * upscale, 3, 1, 1))
        self.upsampler = nn.PixelShuffle(upscale)
    def forward(self, x):
        out = x
        for layer in self.body: out = layer(out)
        out = self.upsampler(out)
        return out + F.interpolate(x, scale_factor=self.upscale, mode='nearest')
torch.set_num_threads(os.cpu_count())
net=SRVGGNetCompact(num_conv=16,upscale=4)
sd=torch.load(os.path.join(HERE,'realesr-animevideov3.pth'),map_location='cpu',weights_only=True); net.load_state_dict(sd.get('params',sd)); net.eval()
def _esr(im):
    x=torch.from_numpy((im[:,:,::-1].astype(np.float32)/255).copy()).permute(2,0,1)[None]
    with torch.inference_mode(): y=net(x)
    y=(y[0].permute(1,2,0).clamp(0,1).numpy()*255).astype(np.uint8)[:,:,::-1]
    h,w=im.shape[:2]; return cv2.resize(y,(w*2,h*2),interpolation=cv2.INTER_AREA)
def esr(im):
    h,w=im.shape[:2]
    if h*w<=STRIP: return _esr(im)
    step=max(64,STRIP//w-2*PAD); parts=[]
    for y in range(0,h,step):
        a=max(0,y-PAD); b=min(h,y+step+PAD); e=min(h,y+step)
        parts.append(_esr(im[a:b])[(y-a)*2:(e-a)*2])
    return np.vstack(parts)
def text_top(im):
    for close in (.032,.055):
        r=_text_top(im,close)
        if r[1]:                                # цветной тёмный низ это титульный кадр, а не подпись
            b=cv2.GaussianBlur(im[r[0]:],(0,0),3).astype(np.float32)
            if (b.max(2)-b.min(2)).mean()>20: r=(im.shape[0],None)
        if r[1] is not None: break
    return r
def _text_top(im,close):
    """Верхняя граница титра (или h, если титра нет) и цвет фона."""
    g=cv2.GaussianBlur(cv2.cvtColor(im,cv2.COLOR_BGR2GRAY),(0,0),1.5); h,w=g.shape
    c=g[:,int(w*.06):int(w*.94)]
    best=(h,None)
    for dark in (True,False):
        f=((c<70) if dark else (c>205)).mean(1)
        # строки букв закрываем промежутками между ними (морфологическое замыкание по вертикали)
        n=int(h*close)|1; p=np.pad(f.astype(np.float32),n,mode='edge').reshape(-1,1); ker=np.ones((n,1),np.uint8)
        f=cv2.erode(cv2.dilate(p,ker),ker)[n:-n,0]
        e=h
        while e>h*.96 and f[e-1]<.85: e-=1      # тонкая кромка скана под титром
        y=e
        while y>0 and f[y-1]>=.85: y-=1
        if h*.06<e-y<h*.45:
            band=im[y:e,int(w*.06):int(w*.94)]; ink=((band.max(2)>150) if dark else (band.min(2)<165)).mean()
            if .003<ink<.45 and y<best[0]: best=(y,dark)
    return best
def color(pic,strength=.65):
    """Растяжка каждого канала (выцветшие красители) + мягкая насыщенность."""
    h,w=pic.shape[:2]; m=pic[int(h*.05):int(h*.95),int(w*.05):int(w*.95)].reshape(-1,3).astype(np.float32)
    f=pic.astype(np.float32); lo=np.percentile(m,.7,0)*.5; hi=np.percentile(m,99.3,0)   # тени не забиваем
    st=(f-lo)/np.maximum(hi-lo,60)*250+3
    f=np.clip(f*(1-strength)+st*strength,0,255)
    # средний тон: частичное выравнивание оттенка гаммой, не до полностью серого
    med=np.clip(np.median(f[::4,::4].reshape(-1,3),0),30,225)/255; t=med.mean()
    g=1+(np.log(t)/np.log(med)-1)*.2
    f=255*(f/255)**np.clip(g,.75,1.33)
    lab=cv2.cvtColor((f/255).astype(np.float32),cv2.COLOR_BGR2LAB)
    ch=np.hypot(lab[...,1],lab[...,2]); k=1+.18*np.exp(-ch/35)
    lab[...,1]*=k; lab[...,2]*=k
    return np.clip(cv2.cvtColor(lab,cv2.COLOR_LAB2BGR)*255,0,255).astype(np.uint8)
def process(im):
    h,w=im.shape[:2]; y,dark=text_top(im)
    src=im.copy(); src[:y]=color(im[:y])
    # цветной шум убираем, яркостную фактуру почти не трогаем
    dn=cv2.fastNlMeansDenoisingColored(src,None,2,8,5,15)
    ai=esr(cv2.fastNlMeansDenoisingColored(src,None,5,8,5,15)).astype(np.float32)
    up=cv2.resize(dn,(w*2,h*2),interpolation=cv2.INTER_LANCZOS4).astype(np.float32)
    # AI только у настоящих контуров; фактура остаётся из оригинала
    g=cv2.GaussianBlur(cv2.cvtColor(dn,cv2.COLOR_BGR2GRAY).astype(np.float32),(0,0),1.6)
    e=np.hypot(cv2.Sobel(g,5,1,0),cv2.Sobel(g,5,0,1))
    e=cv2.GaussianBlur(cv2.dilate(np.clip((e-35)/70,0,1),np.ones((3,3))),(0,0),1.2)
    a=.08+.30*cv2.resize(e,(w*2,h*2))[...,None]
    out=up*(1-a)+ai*a
    out+=.45*(out-cv2.GaussianBlur(out,(0,0),1.5))
    if dark is not None:
        m=(.35*ai+.65*up)[2*y:]; m=m[...,1:]   # без синего канала: в нём больше всего пятен
        t=m.max(2) if dark else m.min(2)        # титр чёрно-белый, цветные пятна не мешают буквам
        bg=np.percentile(t,30) if dark else np.percentile(t,60)
        ink=np.maximum((t-bg if dark else bg-t)-6,0).astype(np.float32)
        # контраст местный: бледные буквы у выцветшего края вытягиваются до той же черноты
        q=cv2.resize(cv2.GaussianBlur(ink,(0,0),1.5),None,fx=.25,fy=.25,interpolation=cv2.INTER_AREA)
        q=cv2.GaussianBlur(cv2.dilate(q,np.ones((15,21),np.uint8)),(0,0),5)
        q=cv2.resize(q,(ink.shape[1],ink.shape[0]))
        k=np.clip(ink/np.maximum(q*.9,110 if dark else 38),0,1)
        f=lambda v:1/(1+np.exp(-7*(v-.36)))
        k=(f(k)-f(0))/(f(1)-f(0)); t=k if dark else 1-k
        t=(12+t*233)[...,None].repeat(3,2)
        k=np.clip(np.arange(t.shape[0])/6,0,1)[:,None,None]
        out[2*y:]=out[2*y:]*(1-k)+t*k
    return np.clip(out,0,255).astype(np.uint8),y,dark
def read(path):
    im=cv2.imdecode(np.fromfile(path,np.uint8),cv2.IMREAD_COLOR)
    if im is None or min(im.shape[:2])<64: return None
    h,w=im.shape[:2]
    if h*w>MAX_PIXELS:
        k=(MAX_PIXELS/(h*w))**.5; im=cv2.resize(im,(round(w*k),round(h*k)),interpolation=cv2.INTER_AREA)
    return im
def main(film):
    try:                                       # при нехватке памяти система закроет обработку, а не Plex или Immich
        with open('/proc/self/oom_score_adj','w') as f: f.write('1000')
    except OSError: pass
    src,out=os.path.join(film,'src'),os.path.join(film,'out'); os.makedirs(out,exist_ok=True)
    for f in sorted(os.listdir(src)):
        if not f.endswith('.img'): continue
        n=f[:-4]; dst=os.path.join(out,n+'.jpg')
        if os.path.exists(dst): continue
        t=time.time(); im=read(os.path.join(src,f))
        if im is None: print('Кадр %d не читается как картинка'%int(n),flush=True); return 2
        o,y,d=process(im); ok,buf=cv2.imencode('.jpg',o,[1,93])
        with open(dst+'.tmp','wb') as fh: fh.write(buf.tobytes()); fh.flush(); os.fsync(fh.fileno())
        os.replace(dst+'.tmp',dst)
        print('кадр %s %dx%d подпись:%s %.1f с'%(n,im.shape[1],im.shape[0],'нет' if d is None else 'да',time.time()-t),flush=True)
    return 0
if __name__=='__main__': sys.exit(main(sys.argv[1]))
