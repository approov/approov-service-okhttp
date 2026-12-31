//
// MIT License
//
// Copyright (c) 2016-present, Approov Ltd.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files
// (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge,
// publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
// subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
// MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR
// ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH
// THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
package io.approov.service.okhttp;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The package depends on the Approov SDK 4.0, which is imported from io.approov.sdk. No source file names the
 * package of the SDK 3.x or the network status that the SDK 4.0 removed. The names are built from parts, so that
 * this file does not name them either.
 */
public class SdkPackage400Test {
    private static final String[] FORBIDDEN = {"com.critical" + "blue", "MITM_" + "DETECTED"};

    @Test
    public void noSourceFileNamesTheSdk3PackageOrTheRemovedStatus() throws IOException {
        // the unit tests run in the module directory
        File[] roots = {new File("src/main"), new File("src/test")};
        List<String> found = new ArrayList<>();
        int scanned = 0;
        for (File root : roots) {
            assertTrue("source root " + root.getAbsolutePath(), root.isDirectory());
            List<File> files = new ArrayList<>();
            collect(root, files);
            for (File file : files) {
                scanned++;
                String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                for (String name : FORBIDDEN) {
                    if (text.contains(name))
                        found.add(file.getPath() + " names " + name);
                }
            }
        }
        assertTrue("no source file was scanned", scanned > 0);
        assertTrue(found.toString(), found.isEmpty());
    }

    private static void collect(File dir, List<File> files) {
        File[] children = dir.listFiles();
        if (children == null)
            return;
        for (File child : children) {
            if (child.isDirectory())
                collect(child, files);
            else if (child.getName().endsWith(".java") || child.getName().endsWith(".pro")
                    || child.getName().endsWith(".kt"))
                files.add(child);
        }
    }
}
