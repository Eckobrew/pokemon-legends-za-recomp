"""Run the production loader patch against known and unknown module builds."""
from pathlib import Path
import shutil, subprocess, sys, tempfile, unittest
sys.path.insert(0, str(Path(__file__).resolve().parent))
import csrc
ROOT = Path(__file__).resolve().parents[1]
class DynamicDisplay(unittest.TestCase):
    def test_build_identity_bounds_and_original_values(self):
        cc = shutil.which('cc') or shutil.which('clang')
        if not cc: self.skipTest('C compiler unavailable')
        source = (ROOT/'nxnative/dm/host/loader.c').read_text()
        body = csrc.function(source, 'static void apply_dynamic_display(')
        code = r'''
#include <assert.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#define LOG(...) ((void)0)
typedef struct { unsigned char *base; size_t size; const char *name, *build_id; } module_t;
typedef int ANativeWindow;
static ANativeWindow window;
static ANativeWindow *dm_front_window(void) { return &window; }
static int ANativeWindow_getWidth(ANativeWindow *w) { return 1600; }
static int ANativeWindow_getHeight(ANativeWindow *w) { return 1000; }
#define DM_GAME_DISPLAY {"known", "width", WIDTH_I32, 0, 1920, 1080}, {"known", "float", WIDTH_F32, 4, 1280, 720}, {"known", "bounds", WIDTH_I32, 8, 1920, 1080}, {"known", "mismatch", WIDTH_I32, 0, 999, 1080}
''' + body + r'''
int main(void) {
    unsigned char memory[12]; int32_t original=1920; float handheld=1280;
    memcpy(memory,&original,4); memcpy(memory+4,&handheld,4); memcpy(memory+8,&original,4);
    module_t m={memory,8,"main","unknown"};
    apply_dynamic_display(&m); int32_t width; memcpy(&width,memory,4); assert(width==1920);
    m.build_id="known"; m.name="sdk"; apply_dynamic_display(&m); memcpy(&width,memory,4); assert(width==1920);
    m.name="main"; apply_dynamic_display(&m); memcpy(&width,memory,4); assert(width==1728);
    memcpy(&handheld,memory+4,4); assert(handheld==1152);
    memcpy(&width,memory+8,4); assert(width==1920);
    apply_dynamic_display(&m); memcpy(&width,memory,4); assert(width==1728);
}
'''
        with tempfile.TemporaryDirectory() as d:
            p=Path(d); (p/'check.c').write_text(code)
            result=subprocess.run([cc,'-std=c11',str(p/'check.c'),'-o',str(p/'check')],capture_output=True,text=True)
            self.assertEqual(result.returncode,0,result.stderr)
            result=subprocess.run([str(p/'check')],capture_output=True,text=True)
            self.assertEqual(result.returncode,0,result.stderr)
