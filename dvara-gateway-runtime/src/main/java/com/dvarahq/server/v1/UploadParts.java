/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.server.v1;

import com.dvarahq.core.exception.GatewayException;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Part;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The uploaded files of a multipart request, found by part name whether or not the part carries a file name.
 *
 * <p>Spring treats only a part with a {@code filename} in its {@code Content-Disposition} as a file. A part
 * without one is read as a form field, so {@code getFiles} does not see it. OpenAI's SDKs send such a part when
 * they are given bytes rather than a file, so it must still count as the upload. This reads those parts as
 * well, with a {@code null} file name.</p>
 */
final class UploadParts {

    /** One uploaded part: its bytes, the file name the client gave (null when none) and its declared type. */
    record Upload(byte[] bytes, String filename, String contentType) {
    }

    private UploadParts() {
    }

    /** Every part named {@code name}, those with a file name first, in the order the request sent them. */
    static List<Upload> all(MultipartHttpServletRequest multipart, String name) {
        List<Upload> out = new ArrayList<>();
        for (MultipartFile file : multipart.getFiles(name)) {
            try {
                out.add(new Upload(file.getBytes(), file.getOriginalFilename(), file.getContentType()));
            } catch (IOException e) {
                throw unreadable(name);
            }
        }
        for (Part part : parts(multipart)) {
            if (name.equals(part.getName()) && part.getSubmittedFileName() == null) {
                try (InputStream in = part.getInputStream()) {
                    out.add(new Upload(in.readAllBytes(), null, part.getContentType()));
                } catch (IOException e) {
                    throw unreadable(name);
                }
            }
        }
        return out;
    }

    /** The first part named {@code name}, or null when the request has none. */
    static Upload first(MultipartHttpServletRequest multipart, String name) {
        List<Upload> all = all(multipart, name);
        return all.isEmpty() ? null : all.getFirst();
    }

    private static Collection<Part> parts(MultipartHttpServletRequest multipart) {
        try {
            return multipart.getParts();
        } catch (IOException | ServletException e) {
            throw new GatewayException("INVALID_REQUEST", "the multipart request could not be read");
        }
    }

    private static GatewayException unreadable(String name) {
        return new GatewayException("INVALID_REQUEST", "the uploaded " + name + " could not be read");
    }
}
