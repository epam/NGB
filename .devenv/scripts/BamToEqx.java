/*
 * BAM -> BAM with every M CIGAR element split into = (sequence match) and X (sequence mismatch),
 * using the same htsjdk the server is built against.
 *
 * NGB issue #1248: PacBio's pbmm2 writes `=`/`X` instead of `M`, and no fixture in the repo
 * exercises that path - every BAM here comes from an aligner that writes plain `M`. Rewriting a
 * real BAM's CIGARs against its own reference is the smallest way to get a fixture pbmm2-shaped
 * enough to test, without vendoring a PacBio BAM.
 *
 *   java -cp '<jar dir>/*' BamToEqx.java <in.bam> <reference.fa> <out.bam>
 *
 * The reference needs a .fai beside it. Reads whose contig is missing from the reference are
 * dropped and counted, same reason as BamToCram: there is nothing to compare their bases
 * against. Unmapped reads, and mapped reads with no `M` in their CIGAR (nothing to split) or a
 * `*` SEQ (no bases to compare), are written unchanged.
 *
 * A base pair counts as `=` only if both sides are a real, non-N base and they match
 * case-insensitively; an `N` on either side is always `X` - `=` asserts identity, and an N is by
 * definition not identified. Every other CIGAR element (I/D/N/S/H/P), every field, flag and tag
 * is copied untouched. The output keeps the input's record order (already coordinate-sorted, per
 * its .bai) and gets a sibling .bai of its own, written the same explicit way BamToCram writes
 * its .crai: open the file back up and hand it to the indexer, so the index name is exactly what
 * we choose - BamHelper.BAI_EXTENSIONS and the existing agnX1...bam.bai fixture both use
 * "<file>.bai", not "<file without .bam>.bai".
 *
 * Every rewritten record is checked on the spot: reference span, read length, alignment end and
 * the position/length of every I/D/N/S/H element must match the original exactly, the new CIGAR
 * must contain no `M`, and the total length of `X` must equal an independently recomputed count
 * of read/reference mismatches over the original `M` blocks. Any violation throws, which exits
 * non-zero.
 */

import htsjdk.samtools.BAMIndexer;
import htsjdk.samtools.Cigar;
import htsjdk.samtools.CigarElement;
import htsjdk.samtools.CigarOperator;
import htsjdk.samtools.SAMFileHeader;
import htsjdk.samtools.SAMFileWriter;
import htsjdk.samtools.SAMFileWriterFactory;
import htsjdk.samtools.SAMRecord;
import htsjdk.samtools.SamReader;
import htsjdk.samtools.SamReaderFactory;
import htsjdk.samtools.ValidationStringency;
import htsjdk.samtools.reference.IndexedFastaSequenceFile;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

public final class BamToEqx {

    private static final Set<CigarOperator> CLIP_INDEL_SKIP =
            EnumSet.of(CigarOperator.I, CigarOperator.D, CigarOperator.N, CigarOperator.S, CigarOperator.H);

    private BamToEqx() {
    }

    public static void main(final String[] args) throws Exception {
        final File bam = new File(args[0]);
        final File fasta = new File(args[1]);
        final File outBam = new File(args[2]);
        final File outBai = new File(outBam.getPath() + ".bai");

        final Set<String> referenceContigs = new HashSet<>();
        try (Stream<String> fai = Files.lines(new File(fasta.getPath() + ".fai").toPath())) {
            fai.forEach(line -> referenceContigs.add(line.split("\t")[0]));
        }
        System.out.println("   reference contigs: " + referenceContigs);

        long totalRead = 0;
        long written = 0;
        long droppedNoReference = 0;
        long unmapped = 0;
        long rewritten = 0;
        long unchangedMapped = 0;
        final Map<CigarOperator, Long> outputOperatorLengths = new EnumMap<>(CigarOperator.class);
        long recordsWithClipIndelSkip = 0;

        try (SamReader reader = SamReaderFactory.makeDefault()
                .validationStringency(ValidationStringency.SILENT)
                .open(bam);
             IndexedFastaSequenceFile reference = new IndexedFastaSequenceFile(fasta)) {

            final SAMFileHeader header = reader.getFileHeader().clone();
            System.out.println("   bam header names " + header.getSequenceDictionary().size()
                    + " contig(s), sort order " + header.getSortOrder());

            try (SAMFileWriter writer = new SAMFileWriterFactory().makeBAMWriter(header, true, outBam)) {
                for (final SAMRecord record : reader) {
                    totalRead++;

                    if (record.getReadUnmappedFlag()) {
                        unmapped++;
                        writer.addAlignment(record);
                        written++;
                        continue;
                    }
                    if (!referenceContigs.contains(record.getReferenceName())) {
                        droppedNoReference++;
                        continue;
                    }

                    final Cigar oldCigar = record.getCigar();
                    final byte[] readBases = record.getReadBases();
                    final boolean hasM = oldCigar.getCigarElements().stream()
                            .anyMatch(e -> e.getOperator() == CigarOperator.M);

                    if (readBases.length == 0 || !hasM) {
                        unchangedMapped++;
                        writer.addAlignment(record);
                        written++;
                        countOperators(record.getCigar(), outputOperatorLengths);
                        if (hasClipIndelSkip(record.getCigar())) {
                            recordsWithClipIndelSkip++;
                        }
                        continue;
                    }

                    rewrite(record, oldCigar, readBases, reference);
                    rewritten++;
                    writer.addAlignment(record);
                    written++;
                    countOperators(record.getCigar(), outputOperatorLengths);
                    if (hasClipIndelSkip(record.getCigar())) {
                        recordsWithClipIndelSkip++;
                    }
                }
            }
        }

        // BAMIndexer needs each SAMRecord's file-source chunk pointers, which the default reader
        // does not attach.
        try (SamReader writtenReader = SamReaderFactory.makeDefault()
                .validationStringency(ValidationStringency.SILENT)
                .enable(SamReaderFactory.Option.INCLUDE_SOURCE_IN_RECORDS)
                .open(outBam)) {
            BAMIndexer.createIndex(writtenReader, outBai);
        }

        System.out.printf("   read %d, wrote %d (%d rewritten, %d unchanged-mapped, %d unmapped), "
                        + "dropped %d off-reference%n",
                totalRead, written, rewritten, unchangedMapped, unmapped, droppedNoReference);
        System.out.println("   output CIGAR operator lengths: " + outputOperatorLengths);
        System.out.println("   output records with >=1 I/D/N/S: " + recordsWithClipIndelSkip);
        System.out.printf("   %s: %d bytes, %s: %d bytes%n",
                outBam.getName(), outBam.length(), outBai.getName(), outBai.length());

        // Read it straight back through the index, so a track that fails to load later is known
        // to be NGB's problem and not a fixture that was never queryable.
        try (SamReader reader = SamReaderFactory.makeDefault()
                .validationStringency(ValidationStringency.SILENT)
                .open(outBam)) {
            final String contig = referenceContigs.iterator().next();
            long inFile = 0;
            try (var query = reader.query(contig, 0, 0, false)) {
                while (query.hasNext()) {
                    query.next();
                    inFile++;
                }
            }
            System.out.printf("   read back: %d record(s) on %s via the .bai%n", inFile, contig);
            if (inFile == 0) {
                throw new IllegalStateException("the BAM answered an indexed query with nothing");
            }
        }
    }

    /**
     * Replaces every `M` element of {@code record}'s CIGAR with maximal runs of `=`/`X`, sets the
     * new CIGAR on the record, and verifies the rewrite did not change anything it must not.
     */
    private static void rewrite(final SAMRecord record, final Cigar oldCigar, final byte[] readBases,
                                 final IndexedFastaSequenceFile reference) {
        final String contig = record.getReferenceName();
        final int alignmentStart = record.getAlignmentStart();
        final int originalAlignmentEnd = record.getAlignmentEnd();
        final byte[] refBases = reference.getSubsequenceAt(contig, alignmentStart, originalAlignmentEnd).getBases();

        final Cigar newCigar = buildEqxCigar(oldCigar, readBases, refBases, alignmentStart);
        final long mismatchesOverM = countMismatchesOverM(oldCigar, readBases, refBases, alignmentStart);

        verify(record.getReadName(), oldCigar, newCigar, alignmentStart, originalAlignmentEnd, mismatchesOverM);

        record.setCigar(newCigar);
    }

    private static Cigar buildEqxCigar(final Cigar oldCigar, final byte[] readBases, final byte[] refBases,
                                        final int alignmentStart) {
        final List<CigarElement> elements = new ArrayList<>();
        int readPos = 0;
        int refPos = alignmentStart;

        for (final CigarElement element : oldCigar.getCigarElements()) {
            final CigarOperator op = element.getOperator();
            final int len = element.getLength();

            if (op == CigarOperator.M) {
                CigarOperator runOp = null;
                int runLen = 0;
                for (int i = 0; i < len; i++) {
                    final CigarOperator thisOp = isMatch(readBases[readPos + i], refBases[refPos + i - alignmentStart])
                            ? CigarOperator.EQ : CigarOperator.X;
                    if (thisOp == runOp) {
                        runLen++;
                    } else {
                        if (runOp != null) {
                            elements.add(new CigarElement(runLen, runOp));
                        }
                        runOp = thisOp;
                        runLen = 1;
                    }
                }
                if (runOp != null) {
                    elements.add(new CigarElement(runLen, runOp));
                }
                readPos += len;
                refPos += len;
            } else {
                elements.add(new CigarElement(len, op));
                if (op.consumesReadBases()) {
                    readPos += len;
                }
                if (op.consumesReferenceBases()) {
                    refPos += len;
                }
            }
        }
        return new Cigar(elements);
    }

    /** Independent of {@link #buildEqxCigar}, so a run-collapsing bug there cannot hide from it. */
    private static long countMismatchesOverM(final Cigar oldCigar, final byte[] readBases, final byte[] refBases,
                                               final int alignmentStart) {
        long mismatches = 0;
        int readPos = 0;
        int refPos = alignmentStart;
        for (final CigarElement element : oldCigar.getCigarElements()) {
            final CigarOperator op = element.getOperator();
            final int len = element.getLength();
            if (op == CigarOperator.M) {
                for (int i = 0; i < len; i++) {
                    if (!isMatch(readBases[readPos + i], refBases[refPos + i - alignmentStart])) {
                        mismatches++;
                    }
                }
            }
            if (op.consumesReadBases()) {
                readPos += len;
            }
            if (op.consumesReferenceBases()) {
                refPos += len;
            }
        }
        return mismatches;
    }

    private static boolean isMatch(final byte readBase, final byte refBase) {
        final char r = Character.toUpperCase((char) readBase);
        final char f = Character.toUpperCase((char) refBase);
        return r != 'N' && f != 'N' && r == f;
    }

    private static void verify(final String readName, final Cigar oldCigar, final Cigar newCigar,
                                final int alignmentStart, final int originalAlignmentEnd,
                                final long mismatchesOverM) {
        final long oldRef = consumedLength(oldCigar, true);
        final long newRef = consumedLength(newCigar, true);
        final long oldRead = consumedLength(oldCigar, false);
        final long newRead = consumedLength(newCigar, false);

        if (oldRef != newRef) {
            fail(readName, "reference span changed: " + oldRef + " -> " + newRef);
        }
        if (oldRead != newRead) {
            fail(readName, "read length changed: " + oldRead + " -> " + newRead);
        }
        final long newAlignmentEnd = alignmentStart + newRef - 1;
        if (newAlignmentEnd != originalAlignmentEnd) {
            fail(readName, "alignment end changed: " + originalAlignmentEnd + " -> " + newAlignmentEnd);
        }
        if (!clipIndelSkipFingerprint(oldCigar, alignmentStart).equals(clipIndelSkipFingerprint(newCigar, alignmentStart))) {
            fail(readName, "I/D/N/S/H positions changed");
        }
        final long xLen = newCigar.getCigarElements().stream()
                .filter(e -> e.getOperator() == CigarOperator.X)
                .mapToLong(CigarElement::getLength)
                .sum();
        if (xLen != mismatchesOverM) {
            fail(readName, "X length " + xLen + " != recomputed mismatch count " + mismatchesOverM);
        }
        if (newCigar.getCigarElements().stream().anyMatch(e -> e.getOperator() == CigarOperator.M)) {
            fail(readName, "rewritten CIGAR still contains M: " + newCigar);
        }
    }

    private static void fail(final String readName, final String message) {
        throw new IllegalStateException(readName + ": " + message);
    }

    /** One entry per I/D/N/S/H element, keyed by its reference position - unaffected by M -> =/X. */
    private static List<String> clipIndelSkipFingerprint(final Cigar cigar, final int alignmentStart) {
        final List<String> fingerprint = new ArrayList<>();
        int refPos = alignmentStart;
        for (final CigarElement element : cigar.getCigarElements()) {
            final CigarOperator op = element.getOperator();
            if (CLIP_INDEL_SKIP.contains(op)) {
                fingerprint.add(op + "@" + refPos + "x" + element.getLength());
            }
            if (op.consumesReferenceBases()) {
                refPos += element.getLength();
            }
        }
        return fingerprint;
    }

    private static long consumedLength(final Cigar cigar, final boolean reference) {
        long n = 0;
        for (final CigarElement element : cigar.getCigarElements()) {
            final boolean consumes = reference
                    ? element.getOperator().consumesReferenceBases()
                    : element.getOperator().consumesReadBases();
            if (consumes) {
                n += element.getLength();
            }
        }
        return n;
    }

    private static boolean hasClipIndelSkip(final Cigar cigar) {
        return cigar.getCigarElements().stream().anyMatch(e -> CLIP_INDEL_SKIP.contains(e.getOperator()));
    }

    private static void countOperators(final Cigar cigar, final Map<CigarOperator, Long> into) {
        for (final CigarElement element : cigar.getCigarElements()) {
            into.merge(element.getOperator(), (long) element.getLength(), Long::sum);
        }
    }
}
