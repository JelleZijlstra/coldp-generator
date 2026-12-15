package org.catalogueoflife.data.mdd;

import org.catalogueoflife.data.GeneratorConfig;
import org.catalogueoflife.data.utils.CsvUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class GeneratorMddTest {
  private static final String[] HEADER = {
      "MDD_syn_ID", "MDD_validity", "MDD_nomenclature_status", "MDD_original_combination",
      "MDD_normalized_original_combination", "MDD_original_rank", "MDD_authority_citation",
      "Hesp_id", "MDD_species_id", "MDD_name_usages", "MDD_comments",
      "MDD_authority_parentheses", "MDD_author", "MDD_year"
  };

  private static String[] row(String validity) {
    return new String[]{"12", validity, "justified_emendation", "Mus example",
        "Mus normalized", "species", "A citation", "123", "1000001", "Usage", "Comment",
        "1", "Author", "1901"};
  }

  private static Generator.Synonym read(String[] header, String[] row) {
    var csv = String.join(",", header) + "\n" + String.join(",", row);
    return Generator.synonym(Generator.dataParser().parseAllRecords(new StringReader(csv)).getFirst());
  }

  @Test
  public void releaseDate() {
    assertEquals("2026-07-28", Generator.releaseDate("[metadata]\nrelease_date = \"2026-07-28\"\n"));
    assertNull(Generator.releaseDate("[metadata]"));
  }

  @Test
  public void readByHeader() {
    assertEquals(new Generator.Synonym("12", "1000001", "synonym", "justified_emendation",
        "species", "Mus example", true, "Author", "1901", "A citation", "Comment"),
        read(HEADER, row("variant_spelling")));
  }

  @Test
  public void mapValidity() {
    for (var value : new String[]{"synonym", "name_combination", "variant_spelling", "misspelling", "reranking"}) {
      assertEquals("synonym", read(HEADER, row(value)).status());
    }
    assertEquals("species", read(HEADER, row("species")).status());
    assertEquals("nomen_dubium", read(HEADER, row("nomen_dubium")).status());
    assertNull(read(HEADER, row("NA")).status());
  }

  @Test(expected = IllegalArgumentException.class)
  public void missingSpeciesIdHeader() {
    var header = HEADER.clone();
    header[8] = "other";
    read(header, row("synonym"));
  }

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void convertRelease() throws Exception {
    var cfg = new GeneratorConfig();
    cfg.source = "mdd";
    cfg.noDownload = true;
    cfg.repository = tmp.newFolder();
    cfg.tmpSourceDir = tmp.newFolder();
    var zip = Files.createDirectories(cfg.tmpDir().toPath()).resolve("mdd.zip");
    try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
      entry(out, "META_v2.5.csv", "Tabs,Columns,Explanation");
      entry(out, "TypeSpecimenMetadata_v2.5.csv", "Type");
      entry(out, "MDD_v2.5.csv", """
          id,sciName,subtribe,genus,specificEpithet,subgenus,phylosort,subclass,order,suborder,superfamily,family,subfamily,tribe,authorityParentheses,authoritySpeciesAuthor,authoritySpeciesYear,authoritySpeciesCitation,authoritySpeciesLink,typeVoucher,typeKind,typeVoucherURIs,typeLocality,typeLocalityLatitude,typeLocalityLongitude,extinct,taxonomyNotes,biogeographicRealm,countryDistribution,distributionNotes,mainCommonName,otherCommonNames,nominalNames,subspecies
          1000001,Mus_musculus,Murina,Mus,musculus,NA,1,Theria,Rodentia,NA,NA,Muridae,Murinae,Murini,0,Linnaeus,1758,NA,NA,NA,NA,NA,NA,NA,NA,0,NA,NA,NA,NA,House mouse,NA,example|other,NA
          1000002,Mus_alpha,Murina,Mus,alpha,NA,2,Theria,Rodentia,NA,NA,Muridae,Murinae,Murini,0,Author,1901,NA,NA,lost (number not known),holotype,NA,\"\"\"Locality A, north",NA,NA,0,NA,NA,NA,NA,NA,NA,NA,NA
          1000003,Mus_beta,Murina,Mus,beta,NA,3,Theria,Rodentia,NA,NA,Muridae,Murinae,Murini,0,Author,1901,NA,NA,lost (number not known),holotype,NA,Locality B,NA,NA,0,NA,NA,NA,NA,NA,NA,NA,NA
          """);
      entry(out, "Species_Syn_Current_v2.5.csv", String.join(",", HEADER) + "\n"
          + String.join(",", row("variant_spelling")));
    }
    new Generator(cfg) {
      @Override
      protected void addMetadata() {
        // Skip DOI resolution in this offline test.
      }
    }.run();
    var lines = Files.readAllLines(cfg.archiveDir().toPath().resolve("NameUsage.tsv"));
    assertEquals(6, lines.size()); // header, incertae sedis, three species, synonym
    assertTrue(lines.get(2).contains("\tMus\t"));
    assertTrue(lines.get(5).startsWith("12\t1000001\tsynonym\tjustified_emendation\tspecies\tMus example"));

    try (var in = Files.newBufferedReader(cfg.archiveDir().toPath().resolve("TypeMaterial.csv"))) {
      var types = CsvUtils.newCsvParser(1024, true).parseAllRecords(in);
      assertEquals(2, types.size());
      assertFalse(types.getFirst().getMetaData().containsColumn("col:ID"));
      assertEquals("1000002", types.getFirst().getString("col:nameID"));
      assertEquals("\"Locality A, north", types.getFirst().getString("col:locality"));
      assertEquals("1000003", types.getLast().getString("col:nameID"));
      assertEquals("Locality B", types.getLast().getString("col:locality"));
      for (var type : types) {
        assertEquals("lost (number not known)", type.getString("col:citation"));
        assertEquals("holotype", type.getString("col:status"));
      }
    }
  }

  private static void entry(ZipOutputStream out, String name, String data) throws Exception {
    out.putNextEntry(new ZipEntry("MDD/" + name));
    out.write(data.getBytes(StandardCharsets.UTF_8));
    out.closeEntry();
  }
}
