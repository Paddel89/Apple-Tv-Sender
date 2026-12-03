#!/usr/bin/env python3
"""Minimal Android binary XML (AXML) encoder for AndroidManifest.xml.
Input: a plain-text manifest XML. Attributes in the android namespace must be in ATTR_IDS."""
import struct, sys, xml.etree.ElementTree as ET
ANDROID_NS = "http://schemas.android.com/apk/res/android"
ATTR_IDS = {
 "theme":0x01010000,"label":0x01010001,"icon":0x01010002,"name":0x01010003,"mimeType":0x01010026,"permission":0x01010006,
 "exported":0x01010010,"launchMode":0x0101001d,"screenOrientation":0x0101001e,"configChanges":0x0101001f,
 "minSdkVersion":0x0101020c,"versionCode":0x0101021b,"versionName":0x0101021c,"targetSdkVersion":0x01010270,
 "allowBackup":0x01010280,"usesCleartextTraffic":0x010104ec,"foregroundServiceType":0x01010599,
 "maxSdkVersion":0x01010271,"required":0x0101028e,"enabled":0x0101000e,
}
INT_ATTRS = {"minSdkVersion","targetSdkVersion","versionCode","maxSdkVersion"}
BOOL_ATTRS = {"exported","allowBackup","usesCleartextTraffic","required","enabled"}
FLAG_ATTRS = {"launchMode":{"standard":0,"singleTop":1,"singleTask":2,"singleInstance":3},
  "screenOrientation":{"unspecified":-1,"portrait":1,"landscape":0},
  "foregroundServiceType":{"dataSync":1,"mediaPlayback":2,"phoneCall":4,"location":8,"connectedDevice":16,"mediaProjection":32,"camera":64,"microphone":128,"specialUse":0x40000000},
  "configChanges":{"orientation":0x80,"screenSize":0x400,"keyboardHidden":0x20,"screenLayout":0x100,"smallestScreenSize":0x800,"keyboard":0x10,"uiMode":0x200}}

def encode(path):
    root = ET.parse(path).getroot()
    strings = []; idx = {}
    def s(x):
        if x not in idx: idx[x]=len(strings); strings.append(x)
        return idx[x]
    # resource-mapped attribute names must come first
    attrnames=[]
    for el in root.iter():
        for k in el.attrib:
            if k.startswith("{"+ANDROID_NS+"}"):
                n=k.split("}")[1]
                if n not in attrnames: attrnames.append(n)
    for n in attrnames: s(n)
    s("android"); s(ANDROID_NS)
    chunks=[]
    def node(typ, body, line=1):
        hdr=struct.pack("<HHIII",typ,16,16+len(body),line,0xffffffff)
        return hdr+body
    chunks.append(node(0x0100, struct.pack("<II", s("android"), s(ANDROID_NS))))
    def walk(el):
        tag=el.tag; ns=0xffffffff
        attrs=[]
        for k,v in el.attrib.items():
            if k.startswith("{"+ANDROID_NS+"}"):
                n=k.split("}")[1]; ans=s(ANDROID_NS)
            else:
                n=k; ans=0xffffffff
            nm=s(n); raw=0xffffffff
            if ans!=0xffffffff and n in INT_ATTRS: t,d=0x10,int(v)
            elif ans!=0xffffffff and n in BOOL_ATTRS: t,d=0x12,(0xffffffff if v=="true" else 0)
            elif ans!=0xffffffff and n in FLAG_ATTRS:
                d=0
                for part in v.split("|"): d|=FLAG_ATTRS[n][part]
                t=0x11; d&=0xffffffff
            else:
                raw=s(v); t,d=0x03,raw
            attrs.append((ans,nm,raw,t,d,ATTR_IDS.get(n,0x7fffffff) if ans!=0xffffffff else 0))
        attrs.sort(key=lambda a:(a[5]==0,a[5]))
        body=struct.pack("<IIHHHHHH",ns,s(tag),20,20,len(attrs),0,0,0)
        for a in attrs:
            body+=struct.pack("<IIIHBBI",a[0],a[1],a[2],8,0,a[3],a[4])
        chunks.append(node(0x0102,body))
        for c in el: walk(c)
        chunks.append(node(0x0103,struct.pack("<II",ns,s(tag))))
    walk(root)
    chunks.append(node(0x0101, struct.pack("<II", s("android"), s(ANDROID_NS))))
    # string pool (UTF-16)
    data=b""; offs=[]
    for x in strings:
        offs.append(len(data)); u=x.encode("utf-16-le")
        data+=struct.pack("<H",len(x))+u+b"\0\0"
    while len(data)%4: data+=b"\0"
    hs=28; start=hs+4*len(strings)
    sp=struct.pack("<HHIIIIII",0x0001,hs,start+len(data),len(strings),0,0,start,0)+b"".join(struct.pack("<I",o) for o in offs)+data
    rm=b"".join(struct.pack("<I",ATTR_IDS[n]) for n in attrnames)
    rm=struct.pack("<HHI",0x0180,8,8+len(rm))+rm
    body=sp+rm+b"".join(chunks)
    return struct.pack("<HHI",0x0003,8,8+len(body))+body
if __name__=="__main__":
    open(sys.argv[2],"wb").write(encode(sys.argv[1]))
