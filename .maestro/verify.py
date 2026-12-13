import sys
import xml.etree.ElementTree as ET
def passed(root):
    cases=list(root.iter('testcase'))
    return (len(cases)==1 and cases[0].get("status")=="SUCCESS" and not any(e.tag in {'failure','error','skipped'} for e in root.iter())
            and all(s.get(k,'0')=='0' for s in root.iter() for k in ('failures','errors','skipped')))
if __name__=='__main__':
    if not passed(ET.parse(sys.argv[1]).getroot()):sys.exit('Incomplete or failed Maestro flow')
    print('VENTRY_MAESTRO_PASS Android 13 dolg-book')
