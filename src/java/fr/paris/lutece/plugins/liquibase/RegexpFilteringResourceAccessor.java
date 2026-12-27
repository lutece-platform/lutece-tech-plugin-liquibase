package fr.paris.lutece.plugins.liquibase;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import fr.paris.lutece.utils.sql.SqlRegexpHelper;
import liquibase.resource.OpenOptions;
import liquibase.resource.Resource;
import liquibase.resource.ResourceAccessor;

/**
 * Filters SQL files before giving them to liquibase.
 *
 * This class is NOT thread-safe. This is not a problem as long as it is only used at lucene core startup on the main thread.
 *
 */
public class RegexpFilteringResourceAccessor implements ResourceAccessor
{
    private static final Logger LOGGER = LogManager.getLogger( );
    private static final String FAIL_ON_ERROR_ATTR = "failOnError:";
    private static final String SQL_EXTENSION = ".sql";
    private static final String COMMENT = "--";
    private static final String MYSQL_COMMENT = "#";
    /** a changeset declaration of a liquibase formatted SQL file */
    private static final Pattern CHANGESET_LINE = Pattern.compile("^\\s*--\\s*changeset\\s+\\S", Pattern.CASE_INSENSITIVE);

    private final ResourceAccessor delegate;
    private final SqlRegexpHelper helper;
    private final boolean forceFailOnErrorFalse;
    // for better performance, re-used for all SQL files
    // this is what makes this class unsafe for use by several threads.
    private final ByteArrayOutputStream byteCache = new ByteArrayOutputStream();
    // for performance again :
    // liquibase reads the same file twice in a row
    // so we note the file name and re-use the byteCache if names match
    private String previousPath = null;

    public RegexpFilteringResourceAccessor(ResourceAccessor delegate, SqlRegexpHelper helper, boolean forceFailOnErrorFalse) throws IOException
    {
        this.delegate = delegate;
        this.helper = helper;
        this.forceFailOnErrorFalse = forceFailOnErrorFalse;
    }

    @Override
    public void close() throws Exception
    {
        delegate.close();
    }

    @Override
    public List<Resource> search(String path, boolean recursive) throws IOException
    {
        return filterResources(delegate.search(path, recursive));
    }

    @Override
    public List<Resource> getAll(String path) throws IOException
    {
        return filterResources(delegate.getAll(path));
    }

    private List<Resource> filterResources(List<Resource> source)
    {
        // always filtered : the changesets without any statement are removed from the SQL files even without SQL rewriting
        return source == null ? source : source.stream().map(FilteringResource::new).collect(Collectors.toList());
    }

    @Override
    public List<String> describeLocations()
    {
        return delegate.describeLocations();
    }

    /**
     * Used by FilteringResource to filter a SQL file
     * @param in the original SQL file
     * @param path path of the original file, used to determine if we can reuse the last cached resource
     * @return a filtered InputStream
     * @throws IOException
     */
    private InputStream filterSQL(InputStream in, String path) throws IOException
    {
        if (previousPath == null || !previousPath.equals(path))
        {
            byteCache.reset();
            boolean sqlFile = path != null && path.endsWith(SQL_EXTENSION);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                    Stream<String> lines = reader.lines();
                    BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(byteCache, StandardCharsets.UTF_8));)
            {
                // lines of the current changeset, written once it is known to hold a statement
                List<String> changeset = new ArrayList<>();
                boolean hasStatement = false;
                boolean[] inBlockComment = { false };
                for (String line : (Iterable<String>) lines::iterator)
                {
                    String filtered = helper != null ? helper.filter(line) : line;
                    if (forceFailOnErrorFalse)
                    {
                        filtered = injectFailOnErrorFalse(filtered);
                    }
                    if (!sqlFile)
                    {
                        writer.append(filtered).append('\n');
                    }
                    else if (CHANGESET_LINE.matcher(filtered).find())
                    {
                        flushChangeset(writer, changeset, hasStatement, path);
                        changeset.add(filtered);
                        hasStatement = false;
                        inBlockComment[0] = false;
                    }
                    else if (changeset.isEmpty())
                    {
                        // before the first changeset ("-- liquibase formatted sql")
                        writer.append(filtered).append('\n');
                    }
                    else
                    {
                        changeset.add(filtered);
                        hasStatement |= isStatement(filtered, inBlockComment);
                    }
                }
                flushChangeset(writer, changeset, hasStatement, path);
            }
            previousPath = path;
        }
        return new ByteArrayInputStream(byteCache.toByteArray());
    }

    /**
     * Writes the lines of a changeset, unless it holds no statement : liquibase refuses such a changeset ("'sql' is required")
     * when it validates the changelog, which stops the startup even when the changeset is only marked as executed by the
     * changelog sync (LUT-30890). It would do nothing : it is left out and never recorded in DATABASECHANGELOG, a statement
     * added to it later runs once.
     *
     * @param writer       the output
     * @param changeset    the lines of the changeset, its declaration first, emptied
     * @param hasStatement whether a line of the changeset is a statement
     * @param path         the SQL file path
     * @throws IOException if the output fails
     */
    private static void flushChangeset(BufferedWriter writer, List<String> changeset, boolean hasStatement, String path) throws IOException
    {
        if (changeset.isEmpty())
        {
            return;
        }
        if (hasStatement)
        {
            for (String line : changeset)
            {
                writer.append(line).append('\n');
            }
        }
        else
        {
            LOGGER.warn("LiquibaseRunner : changeset without any statement left out of {} : {}", path, changeset.get(0).trim());
        }
        changeset.clear();
    }

    /**
     * Tells whether a line of a changeset holds SQL : it is not blank once its comments are removed (-- comments and liquibase directives,
     * # comments of MySQL, block comments which may span several lines). Decided on the line as rewritten by the SQL rules : a rule that
     * empties every line of a changeset leaves it out.
     *
     * @param line           a line of a changeset
     * @param inBlockComment whether the line starts inside a block comment, updated for the next line
     * @return true if the line holds SQL
     */
    static boolean isStatement(String line, boolean[] inBlockComment)
    {
        StringBuilder sql = new StringBuilder();
        int i = 0;
        while (i < line.length())
        {
            if (inBlockComment[0])
            {
                int end = line.indexOf("*/", i);
                if (end < 0)
                {
                    break;
                }
                inBlockComment[0] = false;
                i = end + 2;
            }
            else
            {
                int start = line.indexOf("/*", i);
                int lineComment = firstLineComment(line, i);
                if (lineComment >= 0 && (start < 0 || lineComment < start))
                {
                    // the rest of the line is a comment, a /* in it opens nothing (e.g. -- sql/plugins/* sorts before ...)
                    sql.append(line, i, lineComment);
                    break;
                }
                if (start < 0)
                {
                    sql.append(line, i, line.length());
                    break;
                }
                sql.append(line, i, start);
                inBlockComment[0] = true;
                i = start + 2;
            }
        }
        return !sql.toString().trim().isEmpty();
    }

    /**
     * @param line a line
     * @param from the index to search from
     * @return the index of the first -- or of a # starting the rest of the line (ignoring blanks), -1 if none
     */
    private static int firstLineComment(String line, int from)
    {
        int dashes = line.indexOf(COMMENT, from);
        String rest = line.substring(from);
        int hash = rest.trim().startsWith(MYSQL_COMMENT) ? from + rest.indexOf(MYSQL_COMMENT) : -1;
        return dashes < 0 ? hash : hash < 0 ? dashes : Math.min(dashes, hash);
    }

    /**
     * Injects failOnError:false into changeset declaration lines.
     * Handles both "-- changeset" and "--changeset" formats. Only a declaration : a comment of a changeset that holds the word
     * changeset is part of its text, hence of its checksum, and must stay as it is.
     */
    static String injectFailOnErrorFalse(String line)
    {
        String trimmed = line.trim();
        if (CHANGESET_LINE.matcher(line).find() && !trimmed.contains(FAIL_ON_ERROR_ATTR))
        {
            return line + " failOnError:false";
        }
        return line;
    }

    /**
     * Filters Resources with the configured regexes of SqlRegexpHelper
     */
    private class FilteringResource implements Resource
    {
        private final Resource actual;

        public FilteringResource(Resource actual)
        {
            this.actual = actual;
        }

        public String getPath()
        {
            return actual.getPath();
        }

        public InputStream openInputStream() throws IOException
        {
            return filterSQL(actual.openInputStream(), getPath());
        }

        public boolean isWritable()
        {
            return false;
        }

        public boolean exists()
        {
            return true;
        }

        public Resource resolve(String other)
        {
            return actual.resolve(other);
        }

        public Resource resolveSibling(String other)
        {
            return actual.resolveSibling(other);
        }

        public OutputStream openOutputStream(OpenOptions openOptions) throws IOException
        {
            throw new UnsupportedOperationException();
        }

        public OutputStream openOutputStream(boolean createIfNeeded) throws IOException
        {
            throw new UnsupportedOperationException();
        }

        public URI getUri()
        {
            return actual.getUri();
        }
    }
}
