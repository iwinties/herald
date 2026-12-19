using System.IO.Compression;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Xml;
using System.Xml.Linq;

namespace Herald.TizenInstaller.Signing;

public static class TizenCanonicalizer
{
    internal const string XmlNamespaceUri = "http://www.w3.org/XML/1998/namespace";
    private const string XmlnsNamespaceUri = "http://www.w3.org/2000/xmlns/";
    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false);

    public static string CanonicalizeInclusive(XElement element)
    {
        ArgumentNullException.ThrowIfNull(element);
        return Canonicalize(element, exclusive: false, c14n11: true);
    }

    public static byte[] CanonicalizeInclusiveBytes(XElement element) =>
        Utf8NoBom.GetBytes(CanonicalizeInclusive(element));

    public static string CanonicalizeExclusive(XElement element)
    {
        ArgumentNullException.ThrowIfNull(element);
        return Canonicalize(element, exclusive: true, c14n11: false);
    }

    public static byte[] CanonicalizeExclusiveBytes(XElement element) =>
        Utf8NoBom.GetBytes(CanonicalizeExclusive(element));

    public static string CanonicalizeInclusive(XmlElement element, bool c14n11 = true)
    {
        ArgumentNullException.ThrowIfNull(element);
        return CanonicalizeDom(element, exclusive: false, c14n11: c14n11);
    }

    public static byte[] CanonicalizeInclusiveBytes(XmlElement element, bool c14n11 = true) =>
        Utf8NoBom.GetBytes(CanonicalizeInclusive(element, c14n11));

    public static string CanonicalizeExclusive(XmlElement element)
    {
        ArgumentNullException.ThrowIfNull(element);
        return CanonicalizeDom(element, exclusive: true, c14n11: false);
    }

    public static byte[] CanonicalizeExclusiveBytes(XmlElement element) =>
        Utf8NoBom.GetBytes(CanonicalizeExclusive(element));

    private static string CanonicalizeDom(XmlElement rootElement, bool exclusive, bool c14n11)
    {
        var ancestors = new List<XmlElement>();
        for (XmlNode? parent = rootElement.ParentNode; parent is XmlElement parentEl; parent = parentEl.ParentNode)
        {
            ancestors.Add(parentEl);
        }
        ancestors.Reverse();

        var ancestorInScope = new Dictionary<string, string>(StringComparer.Ordinal);
        var inheritedXmlAttrs = new Dictionary<string, string>(StringComparer.Ordinal);

        foreach (XmlElement ancestor in ancestors)
        {
            ApplyDomNamespaceDeclarations(ancestor, ancestorInScope);
            if (!exclusive)
            {
                CollectInheritedXmlAttributes(ancestor, inheritedXmlAttrs, c14n11);
            }
        }

        var rendered = new Dictionary<string, string>(StringComparer.Ordinal);
        var sb = new StringBuilder(1024);
        WriteDomElement(sb, rootElement, ancestorInScope, rendered, exclusive, c14n11, inheritedXmlAttrs);
        return sb.ToString();
    }

    private static void WriteDomElement(
        StringBuilder sb,
        XmlElement element,
        Dictionary<string, string> parentInScope,
        Dictionary<string, string> parentRendered,
        bool exclusive,
        bool c14n11,
        Dictionary<string, string>? apexInheritedXmlAttrs)
    {
        var inScope = new Dictionary<string, string>(parentInScope, StringComparer.Ordinal);
        ApplyDomNamespaceDeclarations(element, inScope);

        // Preserve the EXACT original lexical prefix from XmlElement.Prefix!
        string elementPrefix = element.Prefix ?? string.Empty;
        string elementQName = elementPrefix.Length == 0
            ? element.LocalName
            : elementPrefix + ":" + element.LocalName;

        var regularAttributes = new List<(string NamespaceUri, string LocalName, string Prefix, string QName, string Value)>();
        var presentXmlLocalNames = new HashSet<string>(StringComparer.Ordinal);

        foreach (XmlAttribute attr in element.Attributes)
        {
            if (IsDomNamespaceDeclaration(attr))
                continue;

            string attrNs = attr.NamespaceURI ?? string.Empty;
            string attrPrefix = attr.Prefix ?? string.Empty;
            string attrQName = attrPrefix.Length == 0
                ? attr.LocalName
                : attrPrefix + ":" + attr.LocalName;

            if (string.Equals(attrNs, XmlNamespaceUri, StringComparison.Ordinal))
            {
                presentXmlLocalNames.Add(attr.LocalName);
            }

            regularAttributes.Add((attrNs, attr.LocalName, attrPrefix, attrQName, attr.Value));
        }

        // Per W3C C14N 1.0 / 1.1, apex elements in inclusive canonicalization inherit ancestor xml:* attributes.
        // In C14N 1.1 §2.4, an ancestor xml:base is joined with any explicit xml:base on the apex element.
        if (!exclusive && apexInheritedXmlAttrs is not null)
        {
            foreach (KeyValuePair<string, string> kv in apexInheritedXmlAttrs)
            {
                if (!presentXmlLocalNames.Contains(kv.Key))
                {
                    if (!(c14n11 && string.Equals(kv.Key, "base", StringComparison.Ordinal) && kv.Value.Length == 0))
                    {
                        regularAttributes.Add((XmlNamespaceUri, kv.Key, "xml", "xml:" + kv.Key, kv.Value));
                    }
                }
                else if (c14n11 && string.Equals(kv.Key, "base", StringComparison.Ordinal))
                {
                    for (int i = 0; i < regularAttributes.Count; i++)
                    {
                        var cur = regularAttributes[i];
                        if (string.Equals(cur.NamespaceUri, XmlNamespaceUri, StringComparison.Ordinal) &&
                            string.Equals(cur.LocalName, "base", StringComparison.Ordinal))
                        {
                            string joinedBase = JoinXmlBase(kv.Value, cur.Value);
                            if (joinedBase.Length == 0)
                            {
                                regularAttributes.RemoveAt(i);
                            }
                            else
                            {
                                regularAttributes[i] = (
                                    cur.NamespaceUri,
                                    cur.LocalName,
                                    cur.Prefix,
                                    cur.QName,
                                    joinedBase);
                            }
                            break;
                        }
                    }
                }
            }
        }

        var nextRendered = new Dictionary<string, string>(parentRendered, StringComparer.Ordinal);
        var namespacesToEmit = new List<(string Prefix, string Uri)>();

        if (!exclusive)
        {
            foreach (KeyValuePair<string, string> kv in inScope)
            {
                if (kv.Key == "xml")
                    continue;

                parentRendered.TryGetValue(kv.Key, out string? renderedUri);
                if (kv.Key.Length == 0)
                {
                    if (!string.Equals(renderedUri ?? string.Empty, kv.Value, StringComparison.Ordinal))
                    {
                        namespacesToEmit.Add((string.Empty, kv.Value));
                        nextRendered[string.Empty] = kv.Value;
                    }
                }
                else if (kv.Value.Length > 0 && !string.Equals(renderedUri, kv.Value, StringComparison.Ordinal))
                {
                    namespacesToEmit.Add((kv.Key, kv.Value));
                    nextRendered[kv.Key] = kv.Value;
                }
            }
        }
        else
        {
            var visiblyUtilized = new HashSet<string>(StringComparer.Ordinal) { elementPrefix };
            foreach (var attr in regularAttributes)
            {
                if (attr.Prefix.Length > 0 && attr.Prefix != "xml")
                    visiblyUtilized.Add(attr.Prefix);
            }

            foreach (string prefix in visiblyUtilized)
            {
                if (prefix == "xml")
                    continue;

                string uri = inScope.TryGetValue(prefix, out string? boundUri) ? boundUri : string.Empty;
                parentRendered.TryGetValue(prefix, out string? renderedUri);

                if (prefix.Length == 0)
                {
                    if (!string.Equals(renderedUri ?? string.Empty, uri, StringComparison.Ordinal))
                    {
                        namespacesToEmit.Add((string.Empty, uri));
                        nextRendered[string.Empty] = uri;
                    }
                }
                else if (uri.Length > 0 && !string.Equals(renderedUri, uri, StringComparison.Ordinal))
                {
                    namespacesToEmit.Add((prefix, uri));
                    nextRendered[prefix] = uri;
                }
            }
        }

        namespacesToEmit.Sort((a, b) => string.CompareOrdinal(a.Prefix, b.Prefix));
        regularAttributes.Sort((a, b) =>
        {
            int nsCmp = string.CompareOrdinal(a.NamespaceUri, b.NamespaceUri);
            return nsCmp != 0 ? nsCmp : string.CompareOrdinal(a.LocalName, b.LocalName);
        });

        sb.Append('<').Append(elementQName);

        foreach (var (prefix, uri) in namespacesToEmit)
        {
            sb.Append(' ');
            if (prefix.Length == 0)
                sb.Append("xmlns=\"");
            else
                sb.Append("xmlns:").Append(prefix).Append("=\"");

            AppendEscapedAttributeValue(sb, uri);
            sb.Append('"');
        }

        foreach (var attr in regularAttributes)
        {
            sb.Append(' ').Append(attr.QName).Append("=\"");
            AppendEscapedAttributeValue(sb, attr.Value);
            sb.Append('"');
        }

        sb.Append('>');

        foreach (XmlNode child in element.ChildNodes)
        {
            switch (child.NodeType)
            {
                case XmlNodeType.Element:
                    WriteDomElement(sb, (XmlElement)child, inScope, nextRendered, exclusive, c14n11, apexInheritedXmlAttrs: null);
                    break;
                case XmlNodeType.Text:
                case XmlNodeType.SignificantWhitespace:
                case XmlNodeType.Whitespace:
                case XmlNodeType.CDATA:
                    AppendEscapedText(sb, child.Value ?? string.Empty);
                    break;
                case XmlNodeType.ProcessingInstruction:
                    var pi = (XmlProcessingInstruction)child;
                    sb.Append("<?").Append(pi.Target);
                    if (!string.IsNullOrEmpty(pi.Data))
                    {
                        sb.Append(' ');
                        sb.Append(pi.Data.Replace("\r\n", "\n", StringComparison.Ordinal).Replace('\r', '\n'));
                    }
                    sb.Append("?>");
                    break;
                case XmlNodeType.Comment:
                    break;
            }
        }

        sb.Append("</").Append(elementQName).Append('>');
    }

    private static bool IsDomNamespaceDeclaration(XmlAttribute attr) =>
        string.Equals(attr.NamespaceURI, XmlnsNamespaceUri, StringComparison.Ordinal) ||
        string.Equals(attr.Name, "xmlns", StringComparison.Ordinal) ||
        attr.Name.StartsWith("xmlns:", StringComparison.Ordinal);

    private static void ApplyDomNamespaceDeclarations(XmlElement element, Dictionary<string, string> inScope)
    {
        foreach (XmlAttribute attr in element.Attributes)
        {
            if (!IsDomNamespaceDeclaration(attr))
                continue;

            string prefix = string.Equals(attr.Name, "xmlns", StringComparison.Ordinal)
                ? string.Empty
                : attr.LocalName;
            inScope[prefix] = attr.Value;
        }
    }

    private static void CollectInheritedXmlAttributes(
        XmlElement ancestor,
        Dictionary<string, string> inheritedXmlAttrs,
        bool c14n11)
    {
        foreach (XmlAttribute attr in ancestor.Attributes)
        {
            if (!string.Equals(attr.NamespaceURI, XmlNamespaceUri, StringComparison.Ordinal))
                continue;

            if (c14n11)
            {
                // C14N 1.1 inherits xml:lang, xml:space, and xml:base (NOT xml:id).
                if (attr.LocalName is "lang" or "space")
                {
                    inheritedXmlAttrs[attr.LocalName] = attr.Value;
                }
                else if (attr.LocalName == "base")
                {
                    inheritedXmlAttrs["base"] = JoinXmlBase(
                        inheritedXmlAttrs.TryGetValue("base", out string? prior) ? prior : null,
                        attr.Value);
                }
            }
            else
            {
                // C14N 1.0 inherits all xml:* attributes from ancestors.
                inheritedXmlAttrs[attr.LocalName] = attr.Value;
            }
        }
    }

    private static string JoinXmlBase(string? baseUri, string relativeOrAbsolute)
    {
        if (string.IsNullOrEmpty(baseUri))
            return relativeOrAbsolute;
        if (string.IsNullOrEmpty(relativeOrAbsolute))
            return baseUri;

        ParsedRfc3986Uri b = ParseRfc3986Uri(baseUri);
        ParsedRfc3986Uri r = ParseRfc3986Uri(relativeOrAbsolute);

        string? targetScheme;
        string? targetAuthority;
        string targetPath;
        string? targetQuery;

        if (r.Scheme is not null)
        {
            targetScheme = r.Scheme;
            targetAuthority = r.Authority;
            targetPath = RemoveDotSegmentsC14n11(r.Path, isRelative: false);
            targetQuery = r.Query;
        }
        else
        {
            if (r.Authority is not null)
            {
                targetAuthority = r.Authority;
                targetPath = RemoveDotSegmentsC14n11(r.Path, isRelative: false);
                targetQuery = r.Query;
            }
            else
            {
                if (string.IsNullOrEmpty(r.Path))
                {
                    targetPath = b.Path;
                    targetQuery = r.Query ?? b.Query;
                }
                else
                {
                    if (r.Path.StartsWith('/'))
                    {
                        targetPath = RemoveDotSegmentsC14n11(r.Path, isRelative: false);
                    }
                    else
                    {
                        string merged = MergePaths(b, r.Path);
                        bool isRelative = b.Scheme is null && b.Authority is null && !merged.StartsWith('/');
                        targetPath = RemoveDotSegmentsC14n11(merged, isRelative);
                    }

                    targetQuery = r.Query;
                }

                targetAuthority = b.Authority;
            }

            targetScheme = b.Scheme;
        }

        var sb = new StringBuilder();
        if (targetScheme is not null)
            sb.Append(targetScheme).Append(':');
        if (targetAuthority is not null)
            sb.Append("//").Append(targetAuthority);
        sb.Append(targetPath);
        if (targetQuery is not null)
            sb.Append('?').Append(targetQuery);
        return sb.ToString();
    }

    private readonly record struct ParsedRfc3986Uri(
        string? Scheme,
        string? Authority,
        string Path,
        string? Query);

    private static ParsedRfc3986Uri ParseRfc3986Uri(string uri)
    {
        int hashIdx = uri.IndexOf('#');
        string withoutFrag = hashIdx >= 0 ? uri[..hashIdx] : uri;

        string? query = null;
        int qIdx = withoutFrag.IndexOf('?');
        string beforeQuery;
        if (qIdx >= 0)
        {
            query = withoutFrag[(qIdx + 1)..];
            beforeQuery = withoutFrag[..qIdx];
        }
        else
        {
            beforeQuery = withoutFrag;
        }

        string? scheme = null;
        string rest = beforeQuery;
        int colonIdx = rest.IndexOf(':');
        if (colonIdx > 0 && IsValidUriScheme(rest.AsSpan(0, colonIdx)))
        {
            scheme = rest[..colonIdx];
            rest = rest[(colonIdx + 1)..];
        }

        string? authority = null;
        string path;
        if (rest.StartsWith("//", StringComparison.Ordinal))
        {
            int slashIdx = rest.IndexOf('/', 2);
            if (slashIdx >= 0)
            {
                authority = rest[2..slashIdx];
                path = rest[slashIdx..];
            }
            else
            {
                authority = rest[2..];
                path = string.Empty;
            }
        }
        else
        {
            path = rest;
        }

        return new ParsedRfc3986Uri(scheme, authority, path, query);
    }

    private static bool IsValidUriScheme(ReadOnlySpan<char> span)
    {
        if (span.Length == 0 || !char.IsAsciiLetter(span[0]))
            return false;
        for (int i = 1; i < span.Length; i++)
        {
            char c = span[i];
            if (!char.IsAsciiLetterOrDigit(c) && c is not ('+' or '-' or '.'))
                return false;
        }
        return true;
    }

    private static string MergePaths(ParsedRfc3986Uri baseUri, string relPath)
    {
        if (baseUri.Authority is not null && string.IsNullOrEmpty(baseUri.Path))
            return "/" + relPath;

        // Per W3C C14N 1.1 §2.4, a base path ending in "." or ".." denotes a directory,
        // so append "/" before stripping any trailing non-directory segment.
        string basePath = baseUri.Path;
        if (string.Equals(basePath, ".", StringComparison.Ordinal) ||
            string.Equals(basePath, "..", StringComparison.Ordinal) ||
            basePath.EndsWith("/.", StringComparison.Ordinal) ||
            basePath.EndsWith("/..", StringComparison.Ordinal))
        {
            basePath += "/";
        }

        int lastSlash = basePath.LastIndexOf('/');
        if (lastSlash < 0)
            return relPath;

        return basePath[..(lastSlash + 1)] + relPath;
    }

    /// <summary>
    /// W3C Canonical XML 1.1 §2.4 / Appendix A <c>remove_dot_segments</c> (preserving leading
    /// <c>../</c> and collapsing empty relative paths to <c>.</c> to match libxml2 C14N 1.1).
    /// </summary>
    private static string RemoveDotSegmentsC14n11(string path, bool isRelative)
    {
        if (string.IsNullOrEmpty(path))
            return string.Empty;

        bool leadingSlash = !isRelative && path.StartsWith('/');
        string[] rawSegments = path.Split('/');
        var stack = new List<string>(rawSegments.Length);

        foreach (string seg in rawSegments)
        {
            if (seg.Length == 0 || string.Equals(seg, ".", StringComparison.Ordinal))
            {
                continue;
            }

            if (string.Equals(seg, "..", StringComparison.Ordinal))
            {
                if (stack.Count > 0 && !string.Equals(stack[^1], "..", StringComparison.Ordinal))
                {
                    stack.RemoveAt(stack.Count - 1);
                }
                else if (isRelative)
                {
                    stack.Add("..");
                }
            }
            else
            {
                stack.Add(seg);
            }
        }

        if (isRelative)
        {
            if (stack.Count == 0)
                return ".";

            bool trailingSlash =
                path.EndsWith('/') ||
                path.EndsWith("/.", StringComparison.Ordinal) ||
                string.Equals(path, ".", StringComparison.Ordinal) ||
                (path.EndsWith("/..", StringComparison.Ordinal) &&
                 !string.Equals(stack[^1], "..", StringComparison.Ordinal));

            return string.Join('/', stack) + (trailingSlash ? "/" : string.Empty);
        }

        bool absTrailingSlash =
            path.EndsWith('/') ||
            path.EndsWith("/.", StringComparison.Ordinal) ||
            path.EndsWith("/..", StringComparison.Ordinal) ||
            string.Equals(path, ".", StringComparison.Ordinal) ||
            string.Equals(path, "..", StringComparison.Ordinal);

        if (stack.Count == 0)
            return leadingSlash ? "/" : string.Empty;

        string joined = string.Join('/', stack);
        if (leadingSlash)
            joined = "/" + joined;
        if (absTrailingSlash)
            joined += "/";
        return joined;
    }

    private static string Canonicalize(XElement rootElement, bool exclusive, bool c14n11)
    {
        var ancestorInScope = new Dictionary<string, string>(StringComparer.Ordinal);
        var inheritedXmlAttrs = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (XElement ancestor in rootElement.Ancestors().Reverse())
        {
            ApplyNamespaceDeclarations(ancestor, ancestorInScope);
            if (!exclusive)
            {
                foreach (XAttribute attr in ancestor.Attributes())
                {
                    if (attr.Name.Namespace != XNamespace.Xml)
                        continue;

                    if (c14n11)
                    {
                        if (attr.Name.LocalName is "lang" or "space")
                            inheritedXmlAttrs[attr.Name.LocalName] = attr.Value;
                        else if (attr.Name.LocalName == "base")
                            inheritedXmlAttrs["base"] = JoinXmlBase(
                                inheritedXmlAttrs.TryGetValue("base", out string? prior) ? prior : null,
                                attr.Value);
                    }
                    else
                    {
                        inheritedXmlAttrs[attr.Name.LocalName] = attr.Value;
                    }
                }
            }
        }

        var rendered = new Dictionary<string, string>(StringComparer.Ordinal);
        var sb = new StringBuilder(1024);
        WriteElement(sb, rootElement, ancestorInScope, rendered, exclusive, c14n11, exclusive ? null : inheritedXmlAttrs);
        return sb.ToString();
    }

    private static void WriteElement(
        StringBuilder sb,
        XElement element,
        Dictionary<string, string> parentInScope,
        Dictionary<string, string> parentRendered,
        bool exclusive,
        bool c14n11,
        Dictionary<string, string>? apexInheritedXmlAttrs)
    {
        var inScope = new Dictionary<string, string>(parentInScope, StringComparer.Ordinal);
        ApplyNamespaceDeclarations(element, inScope);

        string elementPrefix = ResolveElementPrefix(element, inScope);
        string elementQName = elementPrefix.Length == 0
            ? element.Name.LocalName
            : elementPrefix + ":" + element.Name.LocalName;

        var regularAttributes = new List<(string NamespaceUri, string LocalName, string Prefix, string QName, string Value)>();
        var presentXmlLocalNames = new HashSet<string>(StringComparer.Ordinal);
        foreach (XAttribute attr in element.Attributes())
        {
            if (attr.IsNamespaceDeclaration)
                continue;

            string attrNs = attr.Name.NamespaceName;
            string attrPrefix;
            string attrQName;
            if (attrNs.Length == 0)
            {
                attrPrefix = string.Empty;
                attrQName = attr.Name.LocalName;
            }
            else if (attr.Name.Namespace == XNamespace.Xml)
            {
                attrPrefix = "xml";
                attrQName = "xml:" + attr.Name.LocalName;
                presentXmlLocalNames.Add(attr.Name.LocalName);
            }
            else
            {
                attrPrefix = ResolveAttributePrefix(element, attr.Name.Namespace, inScope);
                attrQName = attrPrefix + ":" + attr.Name.LocalName;
            }

            regularAttributes.Add((attrNs, attr.Name.LocalName, attrPrefix, attrQName, attr.Value));
        }

        if (!exclusive && apexInheritedXmlAttrs is not null)
        {
            foreach (KeyValuePair<string, string> kv in apexInheritedXmlAttrs)
            {
                if (!presentXmlLocalNames.Contains(kv.Key))
                {
                    if (!(c14n11 && string.Equals(kv.Key, "base", StringComparison.Ordinal) && kv.Value.Length == 0))
                    {
                        regularAttributes.Add((XmlNamespaceUri, kv.Key, "xml", "xml:" + kv.Key, kv.Value));
                    }
                }
                else if (c14n11 && string.Equals(kv.Key, "base", StringComparison.Ordinal))
                {
                    for (int i = 0; i < regularAttributes.Count; i++)
                    {
                        var cur = regularAttributes[i];
                        if (string.Equals(cur.NamespaceUri, XmlNamespaceUri, StringComparison.Ordinal) &&
                            string.Equals(cur.LocalName, "base", StringComparison.Ordinal))
                        {
                            string joinedBase = JoinXmlBase(kv.Value, cur.Value);
                            if (joinedBase.Length == 0)
                            {
                                regularAttributes.RemoveAt(i);
                            }
                            else
                            {
                                regularAttributes[i] = (
                                    cur.NamespaceUri,
                                    cur.LocalName,
                                    cur.Prefix,
                                    cur.QName,
                                    joinedBase);
                            }
                            break;
                        }
                    }
                }
            }
        }

        var nextRendered = new Dictionary<string, string>(parentRendered, StringComparer.Ordinal);
        var namespacesToEmit = new List<(string Prefix, string Uri)>();

        if (!exclusive)
        {
            foreach (KeyValuePair<string, string> kv in inScope)
            {
                if (kv.Key == "xml")
                    continue;

                parentRendered.TryGetValue(kv.Key, out string? renderedUri);
                if (kv.Key.Length == 0)
                {
                    if (!string.Equals(renderedUri ?? string.Empty, kv.Value, StringComparison.Ordinal))
                    {
                        namespacesToEmit.Add((string.Empty, kv.Value));
                        nextRendered[string.Empty] = kv.Value;
                    }
                }
                else if (kv.Value.Length > 0 && !string.Equals(renderedUri, kv.Value, StringComparison.Ordinal))
                {
                    namespacesToEmit.Add((kv.Key, kv.Value));
                    nextRendered[kv.Key] = kv.Value;
                }
            }
        }
        else
        {
            var visiblyUtilized = new HashSet<string>(StringComparer.Ordinal) { elementPrefix };
            foreach (var attr in regularAttributes)
            {
                if (attr.Prefix.Length > 0 && attr.Prefix != "xml")
                    visiblyUtilized.Add(attr.Prefix);
            }

            foreach (string prefix in visiblyUtilized)
            {
                if (prefix == "xml")
                    continue;

                string uri = inScope.TryGetValue(prefix, out string? boundUri) ? boundUri : string.Empty;
                parentRendered.TryGetValue(prefix, out string? renderedUri);

                if (prefix.Length == 0)
                {
                    if (!string.Equals(renderedUri ?? string.Empty, uri, StringComparison.Ordinal))
                    {
                        namespacesToEmit.Add((string.Empty, uri));
                        nextRendered[string.Empty] = uri;
                    }
                }
                else if (uri.Length > 0 && !string.Equals(renderedUri, uri, StringComparison.Ordinal))
                {
                    namespacesToEmit.Add((prefix, uri));
                    nextRendered[prefix] = uri;
                }
            }
        }

        namespacesToEmit.Sort((a, b) => string.CompareOrdinal(a.Prefix, b.Prefix));
        regularAttributes.Sort((a, b) =>
        {
            int nsCmp = string.CompareOrdinal(a.NamespaceUri, b.NamespaceUri);
            return nsCmp != 0 ? nsCmp : string.CompareOrdinal(a.LocalName, b.LocalName);
        });

        sb.Append('<').Append(elementQName);

        foreach (var (prefix, uri) in namespacesToEmit)
        {
            sb.Append(' ');
            if (prefix.Length == 0)
                sb.Append("xmlns=\"");
            else
                sb.Append("xmlns:").Append(prefix).Append("=\"");

            AppendEscapedAttributeValue(sb, uri);
            sb.Append('"');
        }

        foreach (var attr in regularAttributes)
        {
            sb.Append(' ').Append(attr.QName).Append("=\"");
            AppendEscapedAttributeValue(sb, attr.Value);
            sb.Append('"');
        }

        sb.Append('>');

        foreach (XNode node in element.Nodes())
        {
            switch (node)
            {
                case XElement childElement:
                    WriteElement(sb, childElement, inScope, nextRendered, exclusive, c14n11, apexInheritedXmlAttrs: null);
                    break;
                case XText textNode:
                    AppendEscapedText(sb, textNode.Value);
                    break;
                case XProcessingInstruction pi:
                    sb.Append("<?").Append(pi.Target);
                    if (!string.IsNullOrEmpty(pi.Data))
                    {
                        sb.Append(' ');
                        sb.Append(pi.Data.Replace("\r\n", "\n", StringComparison.Ordinal).Replace('\r', '\n'));
                    }
                    sb.Append("?>");
                    break;
                case XComment:
                    break;
            }
        }

        sb.Append("</").Append(elementQName).Append('>');
    }

    private static void ApplyNamespaceDeclarations(XElement element, Dictionary<string, string> inScope)
    {
        foreach (XAttribute attr in element.Attributes())
        {
            if (!attr.IsNamespaceDeclaration)
                continue;

            string prefix = attr.Name.Namespace == XNamespace.Xmlns ? attr.Name.LocalName : string.Empty;
            inScope[prefix] = attr.Value;
        }
    }

    private static string ResolveElementPrefix(XElement element, Dictionary<string, string> inScope)
    {
        string nsUri = element.Name.NamespaceName;
        if (nsUri.Length == 0)
            return string.Empty;

        if (inScope.TryGetValue(string.Empty, out string? defaultUri) &&
            string.Equals(defaultUri, nsUri, StringComparison.Ordinal))
        {
            return string.Empty;
        }

        string? prefix = element.GetPrefixOfNamespace(element.Name.Namespace);
        if (!string.IsNullOrEmpty(prefix))
            return prefix;

        foreach (KeyValuePair<string, string> kv in inScope)
        {
            if (kv.Key.Length > 0 && string.Equals(kv.Value, nsUri, StringComparison.Ordinal))
                return kv.Key;
        }

        throw new InvalidOperationException(
            $"Cannot resolve namespace prefix for element '{element.Name.LocalName}' in namespace '{nsUri}'.");
    }

    private static string ResolveAttributePrefix(
        XElement element,
        XNamespace attrNamespace,
        Dictionary<string, string> inScope)
    {
        string? prefix = element.GetPrefixOfNamespace(attrNamespace);
        if (!string.IsNullOrEmpty(prefix))
            return prefix;

        foreach (KeyValuePair<string, string> kv in inScope)
        {
            if (kv.Key.Length > 0 && string.Equals(kv.Value, attrNamespace.NamespaceName, StringComparison.Ordinal))
                return kv.Key;
        }

        throw new InvalidOperationException(
            $"Cannot resolve namespace prefix for attribute in namespace '{attrNamespace.NamespaceName}'.");
    }

    private static void AppendEscapedText(StringBuilder sb, string text)
    {
        foreach (char ch in text)
        {
            switch (ch)
            {
                case '&':
                    sb.Append("&amp;");
                    break;
                case '<':
                    sb.Append("&lt;");
                    break;
                case '>':
                    sb.Append("&gt;");
                    break;
                case '\r':
                    sb.Append("&#xD;");
                    break;
                default:
                    sb.Append(ch);
                    break;
            }
        }
    }

    private static void AppendEscapedAttributeValue(StringBuilder sb, string value)
    {
        foreach (char ch in value)
        {
            switch (ch)
            {
                case '&':
                    sb.Append("&amp;");
                    break;
                case '<':
                    sb.Append("&lt;");
                    break;
                case '"':
                    sb.Append("&quot;");
                    break;
                case '\t':
                    sb.Append("&#x9;");
                    break;
                case '\n':
                    sb.Append("&#xA;");
                    break;
                case '\r':
                    sb.Append("&#xD;");
                    break;
                default:
                    sb.Append(ch);
                    break;
            }
        }
    }
}

public static class TizenXmlDsigSigner
{
    public const string XmldsigNs = "http://www.w3.org/2000/09/xmldsig#";
    public const string XmldsigPropNs = "http://www.w3.org/2009/xmldsig-properties";
    public const string ExcC14nUri = "http://www.w3.org/2001/10/xml-exc-c14n#";
    public const string C14n11Uri = "http://www.w3.org/2006/12/xml-c14n11";
    public const string RsaSha256Uri = "http://www.w3.org/2001/04/xmldsig-more#rsa-sha256";
    public const string Sha256Uri = "http://www.w3.org/2001/04/xmlenc#sha256";
    public const string WidgetDigSigBase = "http://www.w3.org/ns/widgets-digsig#";

    public const string AuthorSignatureFileName = "author-signature.xml";
    public const string DistributorSignatureFileName = "signature1.xml";
    public const string AuthorSignatureId = "AuthorSignature";
    public const string DistributorSignatureId = "DistributorSignature";
    public const string AuthorRoleUri = WidgetDigSigBase + "role-author";
    public const string DistributorRoleUri = WidgetDigSigBase + "role-distributor";
    public const string ProfileUri = WidgetDigSigBase + "profile";

    private const int Base64LineWidth = 76;
    private const int UnixRegularFile0644ExternalAttributes = unchecked((int)(0x81A4u << 16));
    private static readonly DateTimeOffset DeterministicEntryTimestamp = new(2020, 1, 1, 0, 0, 0, TimeSpan.Zero);
    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false);

    public static TizenPackageInfo SignPackage(
        string inputPackagePath,
        string outputPackagePath,
        string authorP12Path,
        string distributorP12Path,
        string keystorePassword,
        IReadOnlyDictionary<string, byte[]>? extraEntries = null)
    {
        return SignPackage(
            inputPackagePath,
            outputPackagePath,
            authorP12Path,
            keystorePassword,
            distributorP12Path,
            keystorePassword,
            extraEntries);
    }

    public static TizenPackageInfo SignPackage(
        string inputPackagePath,
        string outputPackagePath,
        string authorP12Path,
        string authorPassword,
        string distributorP12Path,
        string distributorPassword,
        IReadOnlyDictionary<string, byte[]>? extraEntries = null)
    {
        if (string.IsNullOrWhiteSpace(authorP12Path))
            throw new ArgumentException("Author PKCS#12 path must not be empty.", nameof(authorP12Path));
        if (string.IsNullOrWhiteSpace(distributorP12Path))
            throw new ArgumentException("Distributor PKCS#12 path must not be empty.", nameof(distributorP12Path));

        byte[] authorBytes = File.ReadAllBytes(authorP12Path);
        byte[] distributorBytes = File.ReadAllBytes(distributorP12Path);

        return SignPackage(
            inputPackagePath,
            outputPackagePath,
            authorBytes,
            authorPassword,
            distributorBytes,
            distributorPassword,
            extraEntries);
    }

    public static TizenPackageInfo SignPackage(
        string inputPackagePath,
        string outputPackagePath,
        byte[] authorP12Bytes,
        string authorPassword,
        byte[] distributorP12Bytes,
        string distributorPassword,
        IReadOnlyDictionary<string, byte[]>? extraEntries = null)
    {
        if (string.IsNullOrWhiteSpace(inputPackagePath))
            throw new ArgumentException("Input package path must not be empty.", nameof(inputPackagePath));
        if (string.IsNullOrWhiteSpace(outputPackagePath))
            throw new ArgumentException("Output package path must not be empty.", nameof(outputPackagePath));
        ArgumentNullException.ThrowIfNull(authorP12Bytes);
        ArgumentNullException.ThrowIfNull(distributorP12Bytes);

        List<X509Certificate2> authorChain = LoadOrderedPkcs12Chain(authorP12Bytes, authorPassword, "author");
        List<X509Certificate2> distributorChain = LoadOrderedPkcs12Chain(distributorP12Bytes, distributorPassword, "distributor");

        try
        {
            return SignPackageWithChains(inputPackagePath, outputPackagePath, authorChain, distributorChain, extraEntries);
        }
        finally
        {
            DisposeCertificates(authorChain);
            DisposeCertificates(distributorChain);
        }
    }

    private static TizenPackageInfo SignPackageWithChains(
        string inputPackagePath,
        string outputPackagePath,
        IReadOnlyList<X509Certificate2> authorChain,
        IReadOnlyList<X509Certificate2> distributorChain,
        IReadOnlyDictionary<string, byte[]>? extraEntries = null)
    {
        var payloadEntries = new SortedDictionary<string, byte[]>(StringComparer.Ordinal);
        TizenPackageInfo inspectedInput;
        long remainingBytes = TizenPackageInspector.MaxUncompressedBytes;

        using (var inputStream = File.OpenRead(inputPackagePath))
        using (var inputArchive = new ZipArchive(inputStream, ZipArchiveMode.Read, leaveOpen: false))
        {
            inspectedInput = TizenPackageInspector.InspectArchive(inputArchive);

            foreach (ZipArchiveEntry entry in inputArchive.Entries)
            {
                if (entry.FullName.EndsWith('/'))
                    continue;

                if (TizenPackageInspector.IsAnySignaturePathIgnoreCase(entry.FullName))
                    continue;

                byte[] content = TizenPackageInspector.ReadEntryBytesBounded(entry, remainingBytes);
                remainingBytes -= content.Length;
                payloadEntries[entry.FullName] = content;
            }
        }

        if (extraEntries is not null && extraEntries.Count > 0)
        {
            foreach (KeyValuePair<string, byte[]> extra in extraEntries)
            {
                string entryPath = extra.Key ?? string.Empty;
                TizenPackageInspector.ValidateEntryPath(entryPath);
                if (entryPath.EndsWith('/'))
                {
                    throw new ArgumentException($"Extra package entry '{entryPath}' must be a file path, not a directory.", nameof(extraEntries));
                }
                if (TizenPackageInspector.IsAnySignaturePathIgnoreCase(entryPath))
                {
                    throw new ArgumentException($"Extra package entry '{entryPath}' cannot overwrite XMLDSIG signature files.", nameof(extraEntries));
                }
                if (string.Equals(entryPath, "tizen-manifest.xml", StringComparison.OrdinalIgnoreCase) ||
                    string.Equals(entryPath, "config.xml", StringComparison.OrdinalIgnoreCase))
                {
                    throw new ArgumentException($"Extra package entry '{entryPath}' cannot overwrite package manifest files.", nameof(extraEntries));
                }
                if (extra.Value is null || extra.Value.Length == 0)
                {
                    throw new ArgumentException($"Extra package entry '{entryPath}' must have non-empty content.", nameof(extraEntries));
                }
                if (payloadEntries.TryGetValue(entryPath, out byte[]? existing))
                {
                    remainingBytes += existing.Length;
                }
                if (extra.Value.Length > remainingBytes)
                {
                    throw new InvalidDataException($"Extra package entry '{entryPath}' exceeds maximum uncompressed archive size.");
                }
                if (payloadEntries.Count >= TizenPackageInspector.MaxEntryCount && !payloadEntries.ContainsKey(entryPath))
                {
                    throw new InvalidDataException($"Extra package entry '{entryPath}' exceeds maximum archive entry count.");
                }

                remainingBytes -= extra.Value.Length;
                payloadEntries[entryPath] = extra.Value.ToArray();
            }
        }

        if (payloadEntries.Count == 0)
            throw new InvalidDataException("Input package contains no payload files after stripping signatures.");

        byte[] authorSigBytes = BuildSignatureXml(
            signatureId: AuthorSignatureId,
            roleUri: AuthorRoleUri,
            entries: payloadEntries,
            certificateChain: authorChain);

        var distributorEntries = new SortedDictionary<string, byte[]>(payloadEntries, StringComparer.Ordinal)
        {
            [AuthorSignatureFileName] = authorSigBytes,
        };

        byte[] distributorSigBytes = BuildSignatureXml(
            signatureId: DistributorSignatureId,
            roleUri: DistributorRoleUri,
            entries: distributorEntries,
            certificateChain: distributorChain);

        var finalEntries = new SortedDictionary<string, byte[]>(distributorEntries, StringComparer.Ordinal)
        {
            [DistributorSignatureFileName] = distributorSigBytes,
        };

        WriteDeterministicArchiveAtomic(outputPackagePath, finalEntries);

        long totalBytes = 0;
        foreach (byte[] content in finalEntries.Values)
            totalBytes += content.Length;

        return inspectedInput with
        {
            EntryCount = finalEntries.Count,
            TotalUncompressedBytes = totalBytes,
            HasAuthorSignature = true,
            HasDistributorSignature = true,
        };
    }

    private static byte[] BuildSignatureXml(
        string signatureId,
        string roleUri,
        SortedDictionary<string, byte[]> entries,
        IReadOnlyList<X509Certificate2> certificateChain)
    {
        XNamespace ds = XmldsigNs;
        XNamespace dsp = XmldsigPropNs;

        var signedInfo = new XElement(
            ds + "SignedInfo",
            new XElement(ds + "CanonicalizationMethod", new XAttribute("Algorithm", ExcC14nUri)),
            new XElement(ds + "SignatureMethod", new XAttribute("Algorithm", RsaSha256Uri)));

        foreach (KeyValuePair<string, byte[]> item in entries)
        {
            string digestBase64 = Convert.ToBase64String(SHA256.HashData(item.Value));
            signedInfo.Add(
                new XElement(
                    ds + "Reference",
                    new XAttribute("URI", Uri.EscapeDataString(item.Key)),
                    new XElement(ds + "DigestMethod", new XAttribute("Algorithm", Sha256Uri)),
                    new XElement(ds + "DigestValue", digestBase64)));
        }

        signedInfo.Add(
            new XElement(
                ds + "Reference",
                new XAttribute("URI", "#prop"),
                new XElement(
                    ds + "Transforms",
                    new XElement(ds + "Transform", new XAttribute("Algorithm", C14n11Uri))),
                new XElement(ds + "DigestMethod", new XAttribute("Algorithm", Sha256Uri)),
                new XElement(ds + "DigestValue", string.Empty)));

        var x509Data = new XElement(ds + "X509Data");
        foreach (X509Certificate2 cert in certificateChain)
        {
            string wrappedCert = WrapBase64(Convert.ToBase64String(cert.RawData), Base64LineWidth);
            x509Data.Add(new XElement(ds + "X509Certificate", "\n" + wrappedCert + "\n"));
        }

        string targetRef = "#" + signatureId;
        var objectElement = new XElement(
            ds + "Object",
            new XAttribute("Id", "prop"),
            new XElement(
                ds + "SignatureProperties",
                new XAttribute(XNamespace.Xmlns + "dsp", XmldsigPropNs),
                new XElement(
                    ds + "SignatureProperty",
                    new XAttribute("Id", "profile"),
                    new XAttribute("Target", targetRef),
                    new XElement(dsp + "Profile", new XAttribute("URI", ProfileUri))),
                new XElement(
                    ds + "SignatureProperty",
                    new XAttribute("Id", "role"),
                    new XAttribute("Target", targetRef),
                    new XElement(dsp + "Role", new XAttribute("URI", roleUri))),
                new XElement(
                    ds + "SignatureProperty",
                    new XAttribute("Id", "identifier"),
                    new XAttribute("Target", targetRef),
                    new XElement(dsp + "Identifier", string.Empty))));

        var templateDoc = new XDocument(
            new XElement(
                ds + "Signature",
                new XAttribute("Id", signatureId),
                signedInfo,
                new XElement(ds + "SignatureValue", string.Empty),
                new XElement(ds + "KeyInfo", x509Data),
                objectElement));

        byte[] formattedTemplateBytes = SerializeFormattedUtf8(templateDoc);
        XDocument preservedDoc = TizenPackageInspector.ParseXmlSafely(
            formattedTemplateBytes,
            LoadOptions.PreserveWhitespace);

        XElement root = preservedDoc.Root ?? throw new InvalidOperationException("Failed to build XML signature root.");
        XElement propObject = root.Elements(ds + "Object")
            .First(e => string.Equals(e.Attribute("Id")?.Value, "prop", StringComparison.Ordinal));
        byte[] canonicalPropBytes = TizenCanonicalizer.CanonicalizeInclusiveBytes(propObject);
        string propDigestBase64 = Convert.ToBase64String(SHA256.HashData(canonicalPropBytes));

        XElement preservedSignedInfo = root.Element(ds + "SignedInfo")
            ?? throw new InvalidOperationException("Missing SignedInfo element.");
        XElement propDigestElement = preservedSignedInfo.Elements(ds + "Reference")
            .First(r => string.Equals(r.Attribute("URI")?.Value, "#prop", StringComparison.Ordinal))
            .Element(ds + "DigestValue")
            ?? throw new InvalidOperationException("Missing #prop DigestValue element.");
        propDigestElement.Value = propDigestBase64;

        byte[] canonicalSignedInfoBytes = TizenCanonicalizer.CanonicalizeExclusiveBytes(preservedSignedInfo);

        using RSA? rsaSigner = certificateChain[0].GetRSAPrivateKey();
        if (rsaSigner is null)
            throw new CryptographicException($"Leaf certificate for '{signatureId}' does not provide an RSA signing key.");

        byte[] signatureBytes = rsaSigner.SignData(
            canonicalSignedInfoBytes,
            HashAlgorithmName.SHA256,
            RSASignaturePadding.Pkcs1);
        string wrappedSignature = WrapBase64(Convert.ToBase64String(signatureBytes), Base64LineWidth);

        XElement sigValueElement = root.Element(ds + "SignatureValue")
            ?? throw new InvalidOperationException("Missing SignatureValue element.");
        sigValueElement.Value = "\n" + wrappedSignature + "\n";

        string finalXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            root.ToString(SaveOptions.DisableFormatting).Replace("\r\n", "\n", StringComparison.Ordinal) +
            "\n";
        return Utf8NoBom.GetBytes(finalXml);
    }

    private static byte[] SerializeFormattedUtf8(XDocument document)
    {
        var settings = new XmlWriterSettings
        {
            Encoding = Utf8NoBom,
            Indent = true,
            IndentChars = "  ",
            NewLineChars = "\n",
            NewLineHandling = NewLineHandling.Replace,
            OmitXmlDeclaration = false,
        };

        using var ms = new MemoryStream();
        using (var writer = XmlWriter.Create(ms, settings))
        {
            document.Save(writer);
        }

        return ms.ToArray();
    }

    private static List<X509Certificate2> LoadOrderedPkcs12Chain(
        byte[] p12Bytes,
        string password,
        string roleLabel)
    {
        if (p12Bytes.Length == 0)
            throw new InvalidDataException($"PKCS#12 bundle for {roleLabel} is empty.");

        var collection = new X509Certificate2Collection();
        collection.Import(p12Bytes, password, X509KeyStorageFlags.EphemeralKeySet);

        if (collection.Count == 0)
            throw new CryptographicException($"PKCS#12 bundle for {roleLabel} contains no certificates.");

        var allCerts = new List<X509Certificate2>(collection.Count);
        foreach (X509Certificate2 cert in collection)
            allCerts.Add(cert);

        X509Certificate2? leaf = null;
        foreach (X509Certificate2 candidate in allCerts)
        {
            if (candidate.HasPrivateKey)
            {
                if (leaf is not null)
                {
                    // Prefer the end-entity cert that is not an issuer of another cert in the bundle.
                    bool candidateIsIssuer = allCerts.Any(other =>
                        !ReferenceEquals(other, candidate) &&
                        other.IssuerName.RawData.SequenceEqual(candidate.SubjectName.RawData));
                    if (!candidateIsIssuer)
                        leaf = candidate;
                }
                else
                {
                    leaf = candidate;
                }
            }
        }

        if (leaf is null)
        {
            DisposeCertificates(allCerts);
            throw new CryptographicException(
                $"PKCS#12 bundle for {roleLabel} does not contain a certificate with a signing key.");
        }

        using (RSA? checkRsa = leaf.GetRSAPrivateKey())
        {
            if (checkRsa is null)
            {
                DisposeCertificates(allCerts);
                throw new CryptographicException(
                    $"Leaf certificate in {roleLabel} PKCS#12 bundle does not contain an RSA key.");
            }
        }

        var ordered = new List<X509Certificate2>(allCerts.Count) { leaf };
        var remaining = allCerts.Where(c => !ReferenceEquals(c, leaf)).ToList();

        X509Certificate2 current = leaf;
        while (remaining.Count > 0)
        {
            X509Certificate2? issuer = remaining.FirstOrDefault(c =>
                c.SubjectName.RawData.SequenceEqual(current.IssuerName.RawData));
            if (issuer is null)
                break;

            ordered.Add(issuer);
            remaining.Remove(issuer);
            current = issuer;
        }

        if (remaining.Count > 0)
        {
            remaining.Sort((a, b) => string.CompareOrdinal(a.Thumbprint, b.Thumbprint));
            ordered.AddRange(remaining);
        }

        return ordered;
    }

    private static void WriteDeterministicArchiveAtomic(
        string outputPackagePath,
        SortedDictionary<string, byte[]> entries)
    {
        string fullOutputPath = Path.GetFullPath(outputPackagePath);
        string? directory = Path.GetDirectoryName(fullOutputPath);
        if (!string.IsNullOrEmpty(directory))
            Directory.CreateDirectory(directory);

        string tempPath = Path.Combine(
            directory ?? ".",
            "." + Path.GetFileName(fullOutputPath) + "." + Guid.NewGuid().ToString("N") + ".tmp");

        try
        {
            using (var outputStream = new FileStream(
                tempPath,
                FileMode.CreateNew,
                FileAccess.Write,
                FileShare.None))
            using (var zip = new ZipArchive(outputStream, ZipArchiveMode.Create, leaveOpen: false))
            {
                foreach (KeyValuePair<string, byte[]> item in entries)
                {
                    string normalizedName = item.Key.Replace('\\', '/');
                    ZipArchiveEntry entry = zip.CreateEntry(normalizedName, CompressionLevel.Optimal);
                    entry.LastWriteTime = DeterministicEntryTimestamp;
                    entry.ExternalAttributes = UnixRegularFile0644ExternalAttributes;

                    using Stream entryStream = entry.Open();
                    entryStream.Write(item.Value, 0, item.Value.Length);
                }
            }

            File.Move(tempPath, fullOutputPath, overwrite: true);
        }
        catch
        {
            TryDeleteFile(tempPath);
            throw;
        }
    }

    private static string WrapBase64(string base64, int columnWidth)
    {
        if (base64.Length <= columnWidth)
            return base64;

        var sb = new StringBuilder(base64.Length + (base64.Length / columnWidth) + 2);
        for (int offset = 0; offset < base64.Length; offset += columnWidth)
        {
            if (offset > 0)
                sb.Append('\n');
            int len = Math.Min(columnWidth, base64.Length - offset);
            sb.Append(base64, offset, len);
        }

        return sb.ToString();
    }

    private static void DisposeCertificates(IEnumerable<X509Certificate2> certificates)
    {
        foreach (X509Certificate2 cert in certificates)
            cert.Dispose();
    }

    private static void TryDeleteFile(string path)
    {
        try
        {
            if (File.Exists(path))
                File.Delete(path);
        }
        catch
        {
            // Best-effort cleanup after failure.
        }
    }
}
