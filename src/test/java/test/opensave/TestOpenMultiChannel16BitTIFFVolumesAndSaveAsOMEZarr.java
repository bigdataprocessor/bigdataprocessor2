/*-
 * #%L
 * Fiji plugin for inspection and processing of big image data
 * %%
 * Copyright (C) 2018 - 2025 EMBL
 * %%
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */
package test.opensave;

import de.embl.cba.bdp2.BigDataProcessor2;
import de.embl.cba.bdp2.image.Image;
import de.embl.cba.bdp2.log.Logger;
import de.embl.cba.bdp2.save.SaveFileType;
import de.embl.cba.bdp2.save.SavingSettings;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import static de.embl.cba.bdp2.open.NamingSchemes.MULTI_CHANNEL_VOLUMES;
import static de.embl.cba.bdp2.open.NamingSchemes.TIF;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestOpenMultiChannel16BitTIFFVolumesAndSaveAsOMEZarr
{
    @Test
    public void saveAllTimePoints() throws IOException
    {
        Logger.useSystemOut( true );

        final String directory = "src/test/resources/test/tiff-nc2-nt2-16bit";
        final Image image = BigDataProcessor2.openTIFFSeries( directory, MULTI_CHANNEL_VOLUMES + TIF );
        image.setVoxelDimensions( 1.0, 1.0, 1.0 );
        image.setVoxelUnit( "micrometer" );

        assertNotNull( image, "The image should not be null after opening TIFF series." );

        final Path outputDirectory = Path.of( "src/test/resources/test/output/omezarr" );
        final String outputStump = outputDirectory.resolve( image.getName() ).toString();
        final Path zarrRoot = Path.of( outputStump + ".ome.zarr" );

        if ( Files.exists( zarrRoot ) )
        {
            deleteRecursively( zarrRoot );
        }

        Files.createDirectories( outputDirectory );

        final SavingSettings settings = SavingSettings.getDefaults();
        settings.volumesFilePathStump = outputStump;
        settings.fileType = SaveFileType.OMEZarr;
        settings.numProcessingThreads = 2;
        settings.numIOThreads = 2;
        settings.compression = SavingSettings.COMPRESSION_NONE;
        settings.tStart = 0;
        settings.tEnd = image.getNumTimePoints() - 1;

        BigDataProcessor2.saveImageAndWaitUntilDone( image, settings );

        final Path datasetPath = zarrRoot.resolve( "0" );

        assertTrue( Files.isDirectory( zarrRoot ), "OME-Zarr root directory should exist." );
        assertTrue( Files.exists( datasetPath.resolve( "zarr.json" ) ), "OME-Zarr dataset metadata should exist." );
        assertTrue( Files.exists( zarrRoot.resolve( "zarr.json" ) ), "OME-Zarr root metadata should exist." );

        final String rootAttributes = Files.readString( zarrRoot.resolve( "zarr.json" ) );
        assertTrue( rootAttributes.contains( "\"multiscales\"" ), "OME-Zarr root metadata should contain multiscales." );
        assertTrue( rootAttributes.contains( "\"version\":\"0.5\"" ), "OME-Zarr root metadata should target NGFF 0.5." );

        final String datasetMetadata = Files.readString( datasetPath.resolve( "zarr.json" ) );
        assertTrue( datasetMetadata.contains( "\"sharding_indexed\"" ), "OME-Zarr dataset should be sharded." );
        assertTrue( datasetMetadata.contains( "\"dimension_names\":[\"x\",\"y\",\"z\",\"c\",\"t\"]" ), "Dataset axis order should be x,y,z,c,t." );

        try ( Stream< Path > paths = Files.walk( datasetPath ) )
        {
            final boolean hasChunkFile = paths
                    .filter( Files::isRegularFile )
                    .map( path -> path.getFileName().toString() )
                    .anyMatch( name -> !name.startsWith( "." ) );
            assertTrue( hasChunkFile, "OME-Zarr dataset should contain at least one chunk file." );
        }
    }

    private void deleteRecursively( final Path root ) throws IOException
    {
        try ( Stream< Path > paths = Files.walk( root ) )
        {
            paths.sorted( Comparator.reverseOrder() ).forEach( path -> path.toFile().delete() );
        }
    }
}
