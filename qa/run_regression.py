"""Compile actual selected production sources with explicit fake Android dependencies.
This verifies JVM logic, not the Android APK or real Binder/VPN behavior.
"""
import argparse, os, pathlib, subprocess, sys, tempfile, zipfile, json, hashlib
ap=argparse.ArgumentParser()
ap.add_argument('--kotlin-home',type=pathlib.Path,required=True)
ap.add_argument('--coroutines-test',type=pathlib.Path,required=True)
ap.add_argument('--java',default='java')
ap.add_argument('--baseline-archive',type=pathlib.Path)
ap.add_argument('--output',type=pathlib.Path,default=pathlib.Path('qa-results'))
a=ap.parse_args()
root=pathlib.Path(__file__).resolve().parents[1]
a.output.mkdir(parents=True,exist_ok=True)
rels=['app/src/main/java/com/zaneschepke/wireguardautotunnel/'+n for n in ['util/extensions/StringExtensions.kt','service/autotunnel/AutoTunnelEngine.kt','core/privilege/AdbPairingDiscovery.kt','core/compatibility/CompatibilityModeManager.kt']]
with tempfile.TemporaryDirectory(prefix='wgtunnel-qa-') as tmp:
    tmp=pathlib.Path(tmp)
    sources=[root/r for r in rels]
    if a.baseline_archive:
        with zipfile.ZipFile(a.baseline_archive) as z:
            sources=[]
            for rel in rels:
                entry=next(n for n in z.namelist() if n.endswith('/'+rel))
                target=tmp/pathlib.Path(rel).name
                target.write_bytes(z.read(entry)); sources.append(target)
    system_rel='app/src/main/java/com/zaneschepke/wireguardautotunnel/core/compatibility/SystemPrivilegeServiceManager.kt'
    system_source=(root/system_rel).read_text(encoding='utf-8-sig')
    if a.baseline_archive:
        with zipfile.ZipFile(a.baseline_archive) as z:
            entry=next(n for n in z.namelist() if n.endswith('/'+system_rel))
            system_source=z.read(entry).decode('utf-8-sig')
    begin=system_source.index('    private fun pairWirelessDebuggingInternal(')
    end=system_source.index('    private fun savePairingPort',begin)
    fragment=system_source[begin:end]
    subject=tmp/'SystemPrivilegeSubject.kt'
    subject.write_text((root/'qa/system_subject_prefix.txt').read_text(encoding='utf-8-sig')+'\n'+fragment+'\n}\n',encoding='utf-8')
    regression_sources=sorted((root/'qa/regression').rglob('*.kt'))
    if a.baseline_archive:
        # The original archive has no explicit launch API. Compare its existing behavior with
        # the same original 36 cases; the four new launch-API cases apply only to the modified app.
        original_tests=root/'qa/regression/Regression.kt'
        text=original_tests.read_text(encoding='utf-8-sig')
        begin=text.index('fun main() {')+len('fun main() {')
        end=text.index('    test("glob literal regex metacharacters")',begin)
        comparison=tmp/'Regression.kt'
        comparison.write_text(text[:begin]+'\n'+text[end:],encoding='utf-8')
        regression_sources=[comparison if p==original_tests else p for p in regression_sources]
    sources+=regression_sources+[subject]
    compiler=str(a.kotlin_home/'lib/*')
    cp=os.pathsep.join([str(a.kotlin_home/'lib/kotlinx-coroutines-core-jvm.jar'),str(a.coroutines_test)])
    jar=tmp/'regression.jar'
    command=[a.java,'-cp',compiler,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-kotlin-home',str(a.kotlin_home),'-cp',cp,'-include-runtime','-d',str(jar)]+list(map(str,sources))
    compiled=subprocess.run(command,capture_output=True,text=True,encoding='utf-8',errors='replace')
    (a.output/'compile.log').write_text(compiled.stdout+compiled.stderr,encoding='utf-8')
    if compiled.returncode:
        print(compiled.stdout+compiled.stderr); sys.exit(compiled.returncode)
    ran=subprocess.run([a.java,'-cp',str(jar)+os.pathsep+cp,'RegressionKt'],capture_output=True,text=True,encoding='utf-8',errors='replace',timeout=90)
    (a.output/'tests.log').write_text(ran.stdout+ran.stderr,encoding='utf-8')
    receipt={'compile_exit_code':compiled.returncode,'test_exit_code':ran.returncode,'baseline':bool(a.baseline_archive),'production_sources':{rel:hashlib.sha256(path.read_bytes()).hexdigest() for rel,path in zip(rels,sources)},'extracted_pairing_method_sha256':hashlib.sha256(fragment.encode('utf-8')).hexdigest(),'result':next((line for line in ran.stdout.splitlines() if line.startswith('RESULT ')),None)}
    (a.output/'receipt.json').write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding='utf-8')
    print(ran.stdout); print(ran.stderr); sys.exit(ran.returncode)
