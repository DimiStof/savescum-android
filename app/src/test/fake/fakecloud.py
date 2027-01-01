"""Stand-ins for the three services' web addresses."""
import json,io,hashlib,base64,re,time
from urllib.parse import urlsplit,parse_qs,unquote
class Fake:
    def __init__(s): s.items={}; s.n=0; s.approve=False; s.down=False; s.calls=[]; s.sessions={}; s.room=10**9; s.on=None; s.tokens=0; s.expire=False; s.busy=0; s.corrupt=False
    def add(s,**k): s.n+=1; i=f"id{s.n}"; s.items[i]=dict(id=i,t=s.n,**k); return s.items[i]
    def used(s): return sum(len(f.get("data",b"")) for f in s.items.values())
    def find(s,parent,name): return next((f for f in s.items.values() if f["parent"]==parent and f["name"]==name),None)
    def path(s,p):
        cur="root"
        for part in [x for x in p.split("/") if x]:
            f=next((f for f in s.items.values() if f["parent"]==cur and f["name"].lower()==part.lower()),None)
            if not f: return None
            cur=f["id"]
        return cur
    def send(s,method,url,h,data,timeout):
        if s.down: raise OSError("no network")
        u=urlsplit(url); q={k:v[0] for k,v in parse_qs(u.query).items()}; body=data.read() if hasattr(data,"read") else data or b""
        if hasattr(data,"read"): assert int(h["Content-Length"])==len(body)
        s.calls.append((method,u.netloc+u.path)); 
        if s.on: s.on(method,url)
        if s.busy: s.busy-=1; return 429,{"Retry-After":"0"},io.BytesIO(b"{}")
        r=s.route(method,u,q,h,body); code,out=r[0],r[1]; head=r[2] if len(r)>2 else {}
        return code,head,io.BytesIO(out if isinstance(out,bytes) else json.dumps(out).encode())
    def auth(s,h): return h.get("Authorization")==f"Bearer T{s.tokens}"
    def route(s,m,u,q,h,b):
        host,p=u.netloc,u.path
        form={k:v[0] for k,v in parse_qs(b.decode("latin1")).items()} if h.get("Content-Type")=="application/x-www-form-urlencoded" else {}
        if p.endswith("/device/code") or p.endswith("/devicecode"):
            if form["client_id"]=="bad": return 401,{"error":"invalid_client","error_description":"The OAuth client was not found."}
            return 200,{"device_code":"D","user_code":"ABC-DEF",("verification_url" if "google" in host else "verification_uri"):"https://x.test/device","interval":0,"expires_in":900}
        if p.endswith("/token"):
            g=form["grant_type"]
            if "google" in host: assert form["client_secret"]=="sec"
            if g=="refresh_token":
                if form["refresh_token"]!="R": return 400,{"error":"invalid_grant"}
            elif g=="authorization_code":
                if form["code"]!="CODE": return 400,{"error":"invalid_grant"}
                assert len(form["code_verifier"])>=43
            elif not s.approve: return 428 if "google" in host else 400,{"error":"authorization_pending"}
            s.tokens+=1
            return 200,{"access_token":f"T{s.tokens}","expires_in":3600,"refresh_token":"R"}
        if host=="dl.test": assert "Authorization" not in h; return 200,s.items[p[1:]]["data"]
        if s.expire: s.expire=False; s.tokens+=1; return 401,{"error":{"code":401}}
        if not s.auth(h): return 401,{"error":"bad token"}
        if "googleapis" in host: return s.google(m,p,q,h,b)
        if "dropboxapi" in host: return s.dropbox(host,p,h,b)
        return s.graph(m,unquote(u.path),q,h,b)
    def g(s,f): return {"id":f["id"],"name":f["name"],"modifiedTime":str(f["t"]),**({"size":str(len(f["data"])),"sha1Checksum":hashlib.sha1(f["data"]).hexdigest()} if "data" in f else {})}
    def google(s,m,p,q,h,b):
        if p=="/drive/v3/about": return 200,{"user":{"emailAddress":"me@x"},"storageQuota":{"limit":str(s.room),"usage":str(s.used())}}
        if p=="/drive/v3/files" and m=="GET":
            x=re.match(r"'(\w+)' in parents and trashed=false$",q["q"])
            l=[f for f in s.items.values() if (f["parent"]==x[1] if x else "data" not in f)]
            a=int(q.get("pageToken",0)); return 200,{"files":[s.g(f) for f in l[a:a+2]],**({"nextPageToken":str(a+2)} if len(l)>a+2 else {})}
        if p=="/drive/v3/files": j=json.loads(b); assert j["mimeType"].endswith("folder"); return 200,{"id":s.add(name=j["name"],parent="root")["id"]}
        if p=="/upload/drive/v3/files" and m=="POST": j=json.loads(b); s.sessions["u"]=("new",j["name"],j["parents"][0]); return 200,b"",{"Location":"https://www.googleapis.com/upload/session"}
        if p.startswith("/upload/drive/v3/files/"): s.sessions["u"]=("old",p.split("/")[-1]); return 200,b"",{"Location":"https://www.googleapis.com/upload/session"}
        if p=="/upload/session":
            k,*a=s.sessions.pop("u")
            if s.used()+len(b)>s.room: return 403,{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}
            if s.corrupt: b=b+b"x"
            f=s.add(name=a[0],parent=a[1]) if k=="new" else s.items[a[0]]; f["data"]=b; return 200,s.g(f)
        i=p.split("/")[-1]
        if i not in s.items: return 404,{}
        if m=="DELETE": s.items.pop(i); return 204,b""
        if q.get("alt"): return 200,s.items[i]["data"]
        return 200,{"trashed":False}
    def dhash(s,d): return hashlib.sha256(b"".join(hashlib.sha256(d[i:i+(4<<20)]).digest() for i in range(0,len(d),4<<20))).hexdigest()
    def dp(s,f):
        out=[]; 
        while f: out.insert(0,f["name"]); f=s.items.get(f["parent"])
        return "/"+"/".join(out)
    def d(s,f): return {".tag":"file" if "data" in f else "folder","name":f["name"],"path_display":s.dp(f),"path_lower":s.dp(f).lower(),**({"size":len(f["data"]),"content_hash":s.dhash(f["data"])} if "data" in f else {})}
    def dput(s,path,b):
        par,_,name=path.rpartition("/"); pid=s.path(par); f=s.find(pid,name) or s.add(name=name,parent=pid); f["data"]=b; return 200,s.d(f)
    def dropbox(s,host,p,h,b):
        if host.startswith("content"):
            a=json.loads(h["Dropbox-API-Arg"]); assert h["Content-Type"]=="application/octet-stream"
            if p.endswith("/download"): return 200,s.items[s.path(a["path"])]["data"]
            if p.endswith("/files/upload"): return s.dput(a["path"],b)
            if p.endswith("/start"): s.sessions["S"]=b; return 200,{"session_id":"S"}
            assert a["cursor"]["offset"]==len(s.sessions["S"]); s.sessions["S"]+=b
            return (200,b"null") if "append" in p else s.dput(a["commit"]["path"],s.sessions["S"])
        j=json.loads(b)
        if p.endswith("get_current_account"): assert b==b"null"; return 200,{"email":"me@x"}
        if p.endswith("get_space_usage"): return 200,{"used":s.used(),"allocation":{".tag":"individual","allocated":s.room}}
        if p.endswith("/continue"): l=s.cur; a=int(j["cursor"])
        elif p.endswith("list_folder"):
            assert j["path"]!="/"; pid=s.path(j["path"]); a=0
            if pid is None: return 409,{"error_summary":"path/not_found/"}
            l=s.cur=[s.d(f) for f in s.items.values() if f["parent"]==pid]
        elif p.endswith("delete_v2"): s.items.pop(s.path(j["path"])); return 200,{}
        elif p.endswith("create_folder_v2"): par,_,n=j["path"].rpartition("/"); return 200,{"metadata":s.d(s.add(name=n,parent=s.path(par)))}
        return 200,{"entries":l[a:a+2],"cursor":str(a+2),"has_more":len(l)>a+2}
    def q(s,d):
        v=0
        for i,c in enumerate(d):
            for k in range(8):
                if c>>k&1: v^=1<<((i*11+k)%160)
        v^=len(d)<<96; return base64.b64encode(v.to_bytes(20,"little")).decode()
    def o(s,f): 
        if "data" not in f: return {"id":f["id"],"name":f["name"],"size":0,"folder":{}}
        if f.get("qd")!=f["data"]: f["qd"]=f["data"]; f["qh"]=s.q(f["data"])
        return {"id":f["id"],"name":f["name"],"size":len(f["data"]),"file":{"hashes":{"quickXorHash":f["qh"]}}}
    def graph(s,m,p,q,h,b):
        p=p.removeprefix("/v1.0/me/drive")
        if not p: return 200,{"owner":{"user":{"email":"me@x"}},"quota":{"used":s.used(),"total":s.room}}
        if p.startswith("/items/"):
            i=p[7:]
            if m=="DELETE": s.items.pop(i); return 204,b""
            return 200,{**s.o(s.items[i]),"@microsoft.graph.downloadUrl":"https://dl.test/"+i}
        if m=="GET" and (y:=re.match(r"/root:/([^:]+)$",p)):
            i=s.path(y[1]); return (200,{**s.o(s.items[i]),"@microsoft.graph.downloadUrl":"https://dl.test/"+i}) if i else (404,{})
        x=re.match(r"/root(?::/(.*?):)?(/children|/content)$",p); path,act=x[1] or "",x[2]
        if act=="/content": par,_,n=path.rpartition("/"); pid=s.path(par); f=s.find(pid,n) or s.add(name=n,parent=pid); f["data"]=b; return 200,s.o(f)
        pid=s.path(path)
        if pid is None: return 404,{"error":{"code":"itemNotFound"}}
        if m=="POST": return 201,s.o(s.add(name=json.loads(b)["name"],parent=pid))
        l=[s.o(f) for f in s.items.values() if f["parent"]==pid]; a=int(q.get("skip",0))
        return 200,{"value":l[a:a+2],**({"@odata.nextLink":f"https://graph.microsoft.com/v1.0/me/drive{p}?skip={a+2}".replace(" ","%20")} if len(l)>a+2 else {})}
